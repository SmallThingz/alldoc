//! Borrowed descriptor flags shared by the stock JNI and receiving-Activity app.
unsafe extern "C" {
    fn alldoc_descriptor_fcntl(fd: i32, command: i32, argument: i32) -> i32;
}

/// F_GETFL/F_SETFL only. Returns the system result or negative errno; retries
/// EINTR. Never duplicates or closes the caller's descriptor, even on failure.
pub fn fcntl(fd: i32, command: i32, argument: i32) -> i32 {
    // SAFETY: the C boundary accepts integers only and borrows the descriptor.
    unsafe { alldoc_descriptor_fcntl(fd, command, argument) }
}
