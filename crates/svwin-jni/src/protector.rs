//! `VpnService.protect(fd)` bridge.
//!
//! The tunnel routes `0.0.0.0/0` into our own TUN, so every socket the core
//! opens must be excluded from it. [`JniProtector`] keeps a global reference to
//! the `VpnService` that owns the descriptor and calls its `protect(int)`
//! method from whichever thread creates a socket.

use std::os::fd::RawFd;

use jni::JavaVM;
use jni::objects::{GlobalRef, JValue};
use svwin_core::outbound::{ProtectError, SocketProtector};

/// Calls `VpnService.protect(int)` on the service that owns the TUN.
#[derive(Debug)]
pub struct JniProtector {
    vm: JavaVM,
    service: GlobalRef,
}

impl JniProtector {
    /// Creates a protector for `service`, pinned by `service` (a global ref).
    pub fn new(vm: JavaVM, service: GlobalRef) -> Self {
        Self { vm, service }
    }
}

impl SocketProtector for JniProtector {
    fn protect(&self, fd: RawFd) -> Result<(), ProtectError> {
        // Daemon attach keeps worker threads attached without blocking JVM
        // exit; calling it on an attached thread is a no-op.
        let mut env = self
            .vm
            .attach_current_thread_as_daemon()
            .map_err(|error| ProtectError::new(fd, format!("cannot attach to the JVM: {error}")))?;
        let result = env.call_method(self.service.as_obj(), "protect", "(I)Z", &[JValue::Int(fd)]);
        match result {
            Ok(value) => match value.z() {
                Ok(true) => Ok(()),
                Ok(false) => Err(ProtectError::new(fd, "VpnService.protect returned false")),
                Err(error) => Err(ProtectError::new(
                    fd,
                    format!("VpnService.protect returned a non-boolean: {error}"),
                )),
            },
            Err(error) => {
                // A pending Java exception would poison later JNI calls on
                // this thread; the Rust side reports the failure instead.
                let _ = env.exception_clear();
                Err(ProtectError::new(
                    fd,
                    format!("VpnService.protect threw: {error}"),
                ))
            }
        }
    }
}
