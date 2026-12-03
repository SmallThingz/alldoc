cmake_minimum_required(VERSION 3.24)
project(AllDocDotCandidate LANGUAGES C CXX)

# The pinned release archive uses Autotools, unlike the upstream Git tree.
# The selected producer builds its static libraries out of tree first.
set(ALLDOC_GRAPHVIZ_SOURCE "" CACHE PATH "Verified Graphviz 16.1.0 source projection")
set(ALLDOC_GRAPHVIZ_BUILD "" CACHE PATH "Configured static Graphviz 16.1.0 build")
if(NOT EXISTS "${ALLDOC_GRAPHVIZ_SOURCE}/lib/gvc/gvc.h" OR
   NOT EXISTS "${ALLDOC_GRAPHVIZ_BUILD}/config.h")
  message(FATAL_ERROR "Verified Graphviz 16.1.0 sources and a configured static build are required")
endif()
file(STRINGS "${ALLDOC_GRAPHVIZ_BUILD}/config.h" dynamic_plugins
  REGEX "^[ \t]*#[ \t]*define[ \t]+ENABLE_LTDL([ \t]|$)")
if(dynamic_plugins)
  message(FATAL_ERROR "Demand-loaded Graphviz plugins are not part of the selected worker")
endif()
foreach(feature HAVE_EXPAT ORTHO)
  file(STRINGS "${ALLDOC_GRAPHVIZ_BUILD}/config.h" enabled
    REGEX "^[ \t]*#[ \t]*define[ \t]+${feature}[ \t]+1([ \t]|$)")
  if(NOT enabled)
    message(FATAL_ERROR "The selected DOT renderer requires ${feature}")
  endif()
endforeach()
find_package(EXPAT 2.8.5 EXACT REQUIRED)
if(NOT EXPAT_LIBRARY MATCHES "\\.a$")
  message(FATAL_ERROR "The selected pinned static Expat archive is required")
endif()
option(ALLDOC_DOT_EVALUATION_EXECUTABLE "Build the explicit worker evaluation target" OFF)
option(ALLDOC_DOT_MANAGED_FONTS "Build the explicit immutable-font-plan entry" OFF)
option(ALLDOC_DOT_MANAGED_FONT_FIXTURE "Build the explicit fake-font Graphviz fixture" OFF)
set(ALLDOC_DIAGRAM_FONT_INCLUDE_DIR "" CACHE PATH "Pinned AllDoc diagram font ABI include directory")
if(ALLDOC_DOT_MANAGED_FONT_FIXTURE AND NOT ALLDOC_DOT_MANAGED_FONTS)
  message(FATAL_ERROR "The font fixture requires the managed diagram entry")
endif()

function(graphviz_archive name relative)
  set(archive "${ALLDOC_GRAPHVIZ_BUILD}/${relative}")
  if(NOT EXISTS "${archive}")
    message(FATAL_ERROR "Missing selected Graphviz static archive: ${archive}")
  endif()
  add_library(${name} STATIC IMPORTED)
  set_target_properties(${name} PROPERTIES IMPORTED_LOCATION "${archive}")
endfunction()
graphviz_archive(gvplugin_dot_layout plugin/dot_layout/.libs/libgvplugin_dot_layout.a)
graphviz_archive(gvplugin_core plugin/core/.libs/libgvplugin_core.a)
graphviz_archive(gvc lib/gvc/.libs/libgvc.a)
graphviz_archive(pathplan lib/pathplan/.libs/libpathplan.a)
graphviz_archive(cgraph lib/cgraph/.libs/libcgraph.a)
graphviz_archive(cdt lib/cdt/.libs/libcdt.a)
graphviz_archive(xdot lib/xdot/.libs/libxdot.a)
graphviz_archive(gvutil lib/util/.libs/libutil_C.a)

add_library(alldoc_dot_backend STATIC dot_worker.cc dot_parse.c graphviz_plugins.c)
if(ALLDOC_DOT_MANAGED_FONTS)
  if(ALLDOC_DOT_EVALUATION_EXECUTABLE)
    message(FATAL_ERROR "The standalone evaluation entry does not admit a managed font plan")
  endif()
  if(NOT EXISTS "${ALLDOC_DIAGRAM_FONT_INCLUDE_DIR}/alldoc_diagram_fonts.h" OR
     NOT EXISTS "${ALLDOC_DIAGRAM_FONT_INCLUDE_DIR}/alldoc_dot_selection.h" OR
     NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/graphviz_font_shim.c")
    message(FATAL_ERROR "The selected diagram font ABI and Graphviz font shim are required")
  endif()
  target_sources(alldoc_dot_backend PRIVATE graphviz_font_shim.c)
  target_include_directories(alldoc_dot_backend PRIVATE "${ALLDOC_DIAGRAM_FONT_INCLUDE_DIR}")
  target_compile_features(alldoc_dot_backend PRIVATE c_std_11)
  target_compile_definitions(alldoc_dot_backend PRIVATE ALLDOC_DOT_MANAGED_FONTS=1)
  # The combined Rust dispatcher supplies the font ABI and calls only
  # alldoc_dot_main_with_font_plan. This archive alone is not a linked worker.
endif()
target_include_directories(alldoc_dot_backend PRIVATE
  "${ALLDOC_GRAPHVIZ_SOURCE}/lib"
  "${ALLDOC_GRAPHVIZ_SOURCE}/lib/common"
  "${ALLDOC_GRAPHVIZ_SOURCE}/lib/cgraph"
  "${ALLDOC_GRAPHVIZ_SOURCE}/lib/cdt"
  "${ALLDOC_GRAPHVIZ_SOURCE}/lib/gvc"
  "${ALLDOC_GRAPHVIZ_SOURCE}/lib/pathplan"
  "${ALLDOC_GRAPHVIZ_BUILD}"
  "${ALLDOC_GRAPHVIZ_BUILD}/lib/cgraph")
target_compile_features(alldoc_dot_backend PRIVATE cxx_std_17)
target_compile_options(alldoc_dot_backend PRIVATE
  -O2 -fPIC -fstack-protector-strong -ffunction-sections -fdata-sections
  -Wall -Wextra -Werror)
target_compile_definitions(alldoc_dot_backend PRIVATE _FORTIFY_SOURCE=2)
target_link_libraries(alldoc_dot_backend PUBLIC
  "$<LINK_GROUP:RESCAN,gvplugin_dot_layout,gvplugin_core,gvc,pathplan,cgraph,cdt,xdot,gvutil>"
  EXPAT::EXPAT m)
file(STRINGS "${ALLDOC_GRAPHVIZ_BUILD}/config.h" graphviz_zlib
  REGEX "^[ \t]*#[ \t]*define[ \t]+HAVE_LIBZ[ \t]+1([ \t]|$)")
if(graphviz_zlib)
  find_package(ZLIB REQUIRED)
  target_link_libraries(alldoc_dot_backend PUBLIC ZLIB::ZLIB)
endif()
# Propagate to every final ELF consumer, not just the optional evaluation target.
# The wrapper lives in the required worker object, avoiding archive-order loss.
target_link_options(alldoc_dot_backend INTERFACE -Wl,--wrap=gv_fopen)

if(ALLDOC_DOT_MANAGED_FONT_FIXTURE)
  if(NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/graphviz_font_shim_fixture.c")
    message(FATAL_ERROR "The selected managed-font Graphviz fixture is required")
  endif()
  add_executable(alldoc_dot_font_fixture graphviz_font_shim_fixture.c)
  get_target_property(alldoc_dot_fixture_includes alldoc_dot_backend INCLUDE_DIRECTORIES)
  target_include_directories(alldoc_dot_font_fixture PRIVATE ${alldoc_dot_fixture_includes})
  target_compile_features(alldoc_dot_font_fixture PRIVATE c_std_11)
  target_compile_options(alldoc_dot_font_fixture PRIVATE
    -fPIE -fstack-protector-strong -Wall -Wextra -Werror)
  set_target_properties(alldoc_dot_font_fixture PROPERTIES LINKER_LANGUAGE CXX)
  target_link_libraries(alldoc_dot_font_fixture PRIVATE alldoc_dot_backend)
  target_link_options(alldoc_dot_font_fixture PRIVATE
    -pie -Wl,--gc-sections,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384)
endif()

if(ALLDOC_DOT_EVALUATION_EXECUTABLE)
  add_executable(alldoc_dot_candidate dot_main.cc)
  target_compile_features(alldoc_dot_candidate PRIVATE cxx_std_17)
  target_compile_options(alldoc_dot_candidate PRIVATE -fPIE -fstack-protector-strong)
  target_link_libraries(alldoc_dot_candidate PRIVATE alldoc_dot_backend)
  target_link_options(alldoc_dot_candidate PRIVATE
    -pie -Wl,--gc-sections,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384)
endif()
