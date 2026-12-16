//! `rustauto-desk`: desktop TCP phone-side server for testing against Google's
//! Desktop Head Unit (DHU).

use std::env;
use std::process::ExitCode;
use std::sync::atomic::AtomicBool;

use aap_desk::args::{ParseOutcome, parse_args, usage};
use aap_desk::run_desk_server;

static STOP_REQUESTED: AtomicBool = AtomicBool::new(false);

fn main() -> ExitCode {
    let args = match parse_args(env::args().skip(1)) {
        Ok(ParseOutcome::Run(args)) => args,
        Ok(ParseOutcome::Help) => {
            println!("{}", usage());
            return ExitCode::SUCCESS;
        }
        Err(err) => {
            eprintln!("error: {err}\n\n{}", usage());
            return ExitCode::from(2);
        }
    };

    init_tracing();
    signal::install_ctrl_c_handler();

    match run_desk_server(&args, &STOP_REQUESTED) {
        Ok(_) => ExitCode::SUCCESS,
        Err(err) => {
            tracing::error!(error = %err, "{err}");
            ExitCode::FAILURE
        }
    }
}

fn init_tracing() {
    let env_filter = tracing_subscriber::EnvFilter::try_from_default_env()
        .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info"));
    tracing_subscriber::fmt()
        .with_env_filter(env_filter)
        .with_target(false)
        .init();
}

#[cfg(unix)]
mod signal {
    use std::ffi::c_int;
    use std::sync::atomic::Ordering;

    const SIGINT: c_int = 2;
    const SIGTERM: c_int = 15;

    unsafe extern "C" {
        fn signal(sig: c_int, handler: extern "C" fn(c_int)) -> usize;
    }

    extern "C" fn handle_stop_signal(_sig: c_int) {
        // Async-signal-safe: lock-free atomic store only.
        super::STOP_REQUESTED.store(true, Ordering::SeqCst);
    }

    pub fn install_ctrl_c_handler() {
        // SAFETY: `handle_stop_signal` performs only a lock-free atomic store
        // and uses the platform C signal-handler ABI.
        unsafe {
            let _ = signal(SIGINT, handle_stop_signal);
            let _ = signal(SIGTERM, handle_stop_signal);
        }
    }
}

#[cfg(windows)]
mod signal {
    use std::sync::atomic::Ordering;

    const CTRL_C_EVENT: u32 = 0;
    const CTRL_BREAK_EVENT: u32 = 1;
    const CTRL_CLOSE_EVENT: u32 = 2;

    unsafe extern "system" {
        fn SetConsoleCtrlHandler(
            handler: Option<unsafe extern "system" fn(u32) -> i32>,
            add: i32,
        ) -> i32;
    }

    unsafe extern "system" fn handle_ctrl_c(ctrl_type: u32) -> i32 {
        if matches!(
            ctrl_type,
            CTRL_C_EVENT | CTRL_BREAK_EVENT | CTRL_CLOSE_EVENT
        ) {
            super::STOP_REQUESTED.store(true, Ordering::SeqCst);
            1
        } else {
            0
        }
    }

    pub fn install_ctrl_c_handler() {
        // SAFETY: `handle_ctrl_c` performs only a lock-free atomic store and
        // matches the Win32 `PHANDLER_ROUTINE` ABI.
        unsafe {
            let _ = SetConsoleCtrlHandler(Some(handle_ctrl_c), 1);
        }
    }
}

#[cfg(not(any(unix, windows)))]
mod signal {
    pub fn install_ctrl_c_handler() {}
}
