//! Same primitive as stock liballdoc, without enabling its parser JNI transport.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_alldoc_core_DescriptorFlags_fcntlNative(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    fd: i32,
    command: i32,
    argument: i32,
) -> i32 {
    alldoc_documents::descriptor_flags::fcntl(fd, command, argument)
}
