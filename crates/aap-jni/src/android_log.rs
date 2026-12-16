//! Minimal `tracing` writer that forwards log events to Android logcat via
//! `liblog`'s `__android_log_write`, with no extra crate dependencies.

#[cfg(any(target_os = "android", test))]
use std::ffi::CString;
#[cfg(any(target_os = "android", test))]
use std::io;
use std::sync::Once;

use tracing::Level;
#[cfg(any(target_os = "android", test))]
use tracing_subscriber::fmt::MakeWriter;

/// Logcat tag used for all Rust logs emitted by `aap-jni`.
pub const LOG_TAG: &str = "rustauto";

#[cfg(target_os = "android")]
const LOG_TAG_CSTR: &std::ffi::CStr = c"rustauto";

// Constants from Android's `<android/log.h>` (`android_LogPriority`).
#[cfg(any(target_os = "android", test))]
pub(crate) const ANDROID_LOG_VERBOSE: i32 = 2;
#[cfg(any(target_os = "android", test))]
pub(crate) const ANDROID_LOG_DEBUG: i32 = 3;
#[cfg(any(target_os = "android", test))]
pub(crate) const ANDROID_LOG_INFO: i32 = 4;
#[cfg(any(target_os = "android", test))]
pub(crate) const ANDROID_LOG_WARN: i32 = 5;
#[cfg(any(target_os = "android", test))]
pub(crate) const ANDROID_LOG_ERROR: i32 = 6;

#[cfg(target_os = "android")]
#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(
        prio: std::ffi::c_int,
        tag: *const std::ffi::c_char,
        text: *const std::ffi::c_char,
    ) -> std::ffi::c_int;
}

static INIT_ONCE: Once = Once::new();

/// Maps a [`tracing::Level`] to its corresponding `<android/log.h>` priority.
#[cfg(any(target_os = "android", test))]
#[must_use]
pub(crate) const fn level_to_android_prio(level: &Level) -> i32 {
    match *level {
        Level::TRACE => ANDROID_LOG_VERBOSE,
        Level::DEBUG => ANDROID_LOG_DEBUG,
        Level::INFO => ANDROID_LOG_INFO,
        Level::WARN => ANDROID_LOG_WARN,
        Level::ERROR => ANDROID_LOG_ERROR,
    }
}

/// Strips trailing newlines and replaces interior NUL bytes with spaces so the
/// resulting [`CString`] is always valid for `__android_log_write`.
///
/// Returns `None` if nothing remains after trimming trailing newlines.
#[cfg(any(target_os = "android", test))]
pub(crate) fn sanitize_log_line(raw: &[u8]) -> Option<CString> {
    let mut end = raw.len();
    while end > 0 {
        let Some(&b) = raw.get(end - 1) else {
            break;
        };
        if b == b'\n' || b == b'\r' {
            end -= 1;
        } else {
            break;
        }
    }
    let trimmed = raw.get(..end)?;
    if trimmed.is_empty() {
        return None;
    }

    let mut sanitized = Vec::with_capacity(trimmed.len());
    for &b in trimmed {
        sanitized.push(if b == 0 { b' ' } else { b });
    }
    CString::new(sanitized).ok()
}

/// [`MakeWriter`] factory producing per-event [`LogcatWriter`] instances.
#[cfg(any(target_os = "android", test))]
#[derive(Debug, Default, Clone, Copy)]
pub(crate) struct LogcatMakeWriter;

#[cfg(any(target_os = "android", test))]
impl<'a> MakeWriter<'a> for LogcatMakeWriter {
    type Writer = LogcatWriter;

    fn make_writer(&'a self) -> Self::Writer {
        LogcatWriter::new(ANDROID_LOG_INFO)
    }

    fn make_writer_for(&'a self, meta: &tracing::Metadata<'_>) -> Self::Writer {
        LogcatWriter::new(level_to_android_prio(meta.level()))
    }
}

/// Buffered writer that flushes one formatted `tracing` event to logcat on
/// drop.
#[cfg(any(target_os = "android", test))]
#[derive(Debug)]
pub(crate) struct LogcatWriter {
    prio: i32,
    buf: Vec<u8>,
}

#[cfg(any(target_os = "android", test))]
impl LogcatWriter {
    fn new(prio: i32) -> Self {
        Self {
            prio,
            buf: Vec::with_capacity(128),
        }
    }

    fn flush_to_logcat(&mut self) {
        if self.buf.is_empty() {
            return;
        }
        let Some(cstr) = sanitize_log_line(&self.buf) else {
            self.buf.clear();
            return;
        };
        self.buf.clear();

        #[cfg(target_os = "android")]
        {
            // SAFETY: Both `LOG_TAG_CSTR` and `cstr` are valid NUL-terminated
            // C strings alive for the duration of this call.
            let _ = unsafe { __android_log_write(self.prio, LOG_TAG_CSTR.as_ptr(), cstr.as_ptr()) };
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = (self.prio, cstr);
        }
    }
}

#[cfg(any(target_os = "android", test))]
impl io::Write for LogcatWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.buf.extend_from_slice(buf);
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        self.flush_to_logcat();
        Ok(())
    }
}

#[cfg(any(target_os = "android", test))]
impl Drop for LogcatWriter {
    fn drop(&mut self) {
        self.flush_to_logcat();
    }
}

/// Initializes global `tracing` logging once (idempotent).
///
/// On Android, installs a `tracing_subscriber` writing to logcat under tag
/// `"rustauto"` without ANSI escapes or redundant timestamps. On host targets,
/// installs a standard `tracing_subscriber` formatter.
pub fn init_logging() {
    INIT_ONCE.call_once(|| {
        #[cfg(target_os = "android")]
        {
            let _ = tracing_subscriber::fmt()
                .with_writer(LogcatMakeWriter)
                .with_ansi(false)
                .without_time()
                .with_max_level(Level::INFO)
                .try_init();
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = tracing_subscriber::fmt()
                .with_max_level(Level::INFO)
                .try_init();
        }
    });
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use super::*;

    #[test]
    fn level_mapping_matches_android_log_h() {
        assert_eq!(level_to_android_prio(&Level::TRACE), 2);
        assert_eq!(level_to_android_prio(&Level::DEBUG), 3);
        assert_eq!(level_to_android_prio(&Level::INFO), 4);
        assert_eq!(level_to_android_prio(&Level::WARN), 5);
        assert_eq!(level_to_android_prio(&Level::ERROR), 6);
    }

    #[test]
    fn sanitize_strips_trailing_newlines_and_replaces_interior_nuls() {
        let line = sanitize_log_line(b"hello\0world\r\n").expect("non-empty line");
        assert_eq!(line.to_str().expect("utf8"), "hello world");
        assert!(sanitize_log_line(b"\r\n\n").is_none());
        assert!(sanitize_log_line(b"").is_none());
    }

    #[test]
    fn logcat_writer_buffers_and_flushes_cleanly() {
        let factory = LogcatMakeWriter;
        let mut writer = factory.make_writer();
        writer.write_all(b"test line\n").expect("write");
        writer.flush().expect("flush");
    }
}
