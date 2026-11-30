/* AllDoc's selected DOT/SVG evaluation closure; static registration only. */
#include <gvplugin.h>

extern gvplugin_installed_t gvdevice_svg_types[];
extern gvplugin_installed_t gvrender_svg_types[];

static gvplugin_api_t alldoc_svg_apis[] = {
    {API_device, gvdevice_svg_types},
    {API_render, gvrender_svg_types},
    {(api_t)0, 0}
};

gvplugin_library_t alldoc_svg_library = {"core", alldoc_svg_apis};
