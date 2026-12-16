//! Command-line argument parsing for `rustauto-desk` using `std::env::args` only.

use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;

use thiserror::Error;

/// Default TCP listen address matching Google's Desktop Head Unit (DHU).
pub const DEFAULT_LISTEN_ADDR: SocketAddr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 5277);

/// Default `device_name` sent in `SERVICE_DISCOVERY_REQUEST`.
pub const DEFAULT_DEVICE_NAME: &str = "rustauto-desk";

/// Default `device_brand` sent in `SERVICE_DISCOVERY_REQUEST`.
pub const DEFAULT_DEVICE_BRAND: &str = "rustauto";

/// A certificate/key PEM file pair representing one phone identity.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IdentityPaths {
    /// Path to the PEM-encoded certificate (or certificate chain).
    pub cert: PathBuf,
    /// Path to the matching PEM-encoded private key.
    pub key: PathBuf,
}

/// Parsed command-line arguments for `rustauto-desk`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeskArgs {
    /// Ordered list of `(cert, key)` pairs; position equals identity index.
    pub identities: Vec<IdentityPaths>,
    /// TCP socket address to listen on.
    pub listen: SocketAddr,
    /// Device name sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_name: String,
    /// Device brand sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_brand: String,
    /// Optional path to an H.264 Annex B file to stream (defaults to the bundled clip).
    pub video_path: Option<PathBuf>,
    /// Disable streaming video frames to the head unit.
    pub no_video: bool,
    /// Optional FPS override (defaults to the chosen head-unit video config's fps).
    pub fps: Option<u32>,
    /// Whether to log a header line for every received AAP message.
    pub verbose: bool,
    /// Whether to exit after completing the first session instead of looping.
    pub once: bool,
}

/// Result of parsing CLI arguments.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ParseOutcome {
    /// Valid configuration ready to run.
    Run(DeskArgs),
    /// Caller requested `-h` or `--help`.
    Help,
}

/// Errors produced when parsing CLI arguments.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
pub enum ArgError {
    /// A flag requiring a value was not followed by one.
    #[error("missing value for {flag}")]
    MissingValue {
        /// Flag name (e.g. `--cert`).
        flag: String,
    },

    /// `--listen` could not be parsed as a `SocketAddr`.
    #[error("invalid --listen address '{value}': {detail}")]
    InvalidListenAddr {
        /// Raw value passed to `--listen`.
        value: String,
        /// Parser error message.
        detail: String,
    },

    /// `--fps` could not be parsed as a positive integer.
    #[error("invalid --fps value '{value}': {detail}")]
    InvalidFps {
        /// Raw value passed to `--fps`.
        value: String,
        /// Validation or parser error message.
        detail: String,
    },

    /// No `--cert`/`--key` pair was provided.
    #[error("at least one --cert PATH --key PATH pair is required")]
    MissingIdentity,

    /// The number of `--cert` flags did not equal the number of `--key` flags.
    #[error(
        "mismatched --cert ({certs}) and --key ({keys}) arguments; each --cert needs a matching --key"
    )]
    MismatchedCertKey {
        /// Count of `--cert` flags provided.
        certs: usize,
        /// Count of `--key` flags provided.
        keys: usize,
    },

    /// An unrecognized flag or unexpected positional argument was passed.
    #[error("unexpected argument: {arg}")]
    UnexpectedArg {
        /// The unrecognized argument string.
        arg: String,
    },
}

/// Short CLI usage string printed on `--help` or bad arguments.
#[must_use]
pub fn usage() -> &'static str {
    concat!(
        "Usage: rustauto-desk --cert PATH --key PATH [OPTIONS]\n",
        "\n",
        "Options:\n",
        "  --cert PATH           Certificate PEM path (repeatable; paired with --key)\n",
        "  --key PATH            Private key PEM path (repeatable; paired with --cert)\n",
        "  --listen ADDR         TCP address to listen on (default: 127.0.0.1:5277)\n",
        "  --device-name NAME    Device name in service discovery (default: \"rustauto-desk\")\n",
        "  --device-brand NAME   Device brand in service discovery (default: \"rustauto\")\n",
        "  --video PATH          H.264 Annex B file to stream (default: bundled test pattern)\n",
        "  --no-video            Do not stream video frames\n",
        "  --fps N               Override video frame rate (default: head unit's chosen config)\n",
        "  --verbose             Log a header line for every received message\n",
        "  --once                Exit after the first session instead of looping\n",
        "  -h, --help            Print this usage message and exit",
    )
}

/// Parses command-line arguments (excluding `argv[0]`).
pub fn parse_args<I, S>(args: I) -> Result<ParseOutcome, ArgError>
where
    I: IntoIterator<Item = S>,
    S: Into<String>,
{
    let mut iter = args.into_iter().map(Into::into);
    let mut certs: Vec<PathBuf> = Vec::new();
    let mut keys: Vec<PathBuf> = Vec::new();
    let mut listen = DEFAULT_LISTEN_ADDR;
    let mut device_name = DEFAULT_DEVICE_NAME.to_owned();
    let mut device_brand = DEFAULT_DEVICE_BRAND.to_owned();
    let mut video_path: Option<PathBuf> = None;
    let mut no_video = false;
    let mut fps: Option<u32> = None;
    let mut verbose = false;
    let mut once = false;

    while let Some(arg) = iter.next() {
        let (flag, inline_value) = split_inline_flag(&arg);
        match flag {
            "-h" | "--help" => return Ok(ParseOutcome::Help),
            "--verbose" if inline_value.is_none() => verbose = true,
            "--once" if inline_value.is_none() => once = true,
            "--no-video" if inline_value.is_none() => no_video = true,
            "--cert" => {
                let value = take_value(flag, inline_value, &mut iter)?;
                certs.push(PathBuf::from(value));
            }
            "--key" => {
                let value = take_value(flag, inline_value, &mut iter)?;
                keys.push(PathBuf::from(value));
            }
            "--listen" => {
                let value = take_value(flag, inline_value, &mut iter)?;
                listen =
                    value
                        .parse::<SocketAddr>()
                        .map_err(|err| ArgError::InvalidListenAddr {
                            value,
                            detail: err.to_string(),
                        })?;
            }
            "--device-name" => {
                device_name = take_value(flag, inline_value, &mut iter)?;
            }
            "--device-brand" => {
                device_brand = take_value(flag, inline_value, &mut iter)?;
            }
            "--video" => {
                let value = take_value(flag, inline_value, &mut iter)?;
                video_path = Some(PathBuf::from(value));
            }
            "--fps" => {
                let value = take_value(flag, inline_value, &mut iter)?;
                let parsed = value.parse::<u32>().map_err(|err| ArgError::InvalidFps {
                    value: value.clone(),
                    detail: err.to_string(),
                })?;
                if parsed == 0 {
                    return Err(ArgError::InvalidFps {
                        value,
                        detail: "must be greater than 0".to_owned(),
                    });
                }
                fps = Some(parsed);
            }
            _ => return Err(ArgError::UnexpectedArg { arg }),
        }
    }

    if certs.len() != keys.len() {
        return Err(ArgError::MismatchedCertKey {
            certs: certs.len(),
            keys: keys.len(),
        });
    }
    if certs.is_empty() {
        return Err(ArgError::MissingIdentity);
    }

    let identities = certs
        .into_iter()
        .zip(keys)
        .map(|(cert, key)| IdentityPaths { cert, key })
        .collect();

    Ok(ParseOutcome::Run(DeskArgs {
        identities,
        listen,
        device_name,
        device_brand,
        video_path,
        no_video,
        fps,
        verbose,
        once,
    }))
}

fn split_inline_flag(arg: &str) -> (&str, Option<&str>) {
    if arg.starts_with("--") {
        if let Some((flag, value)) = arg.split_once('=') {
            return (flag, Some(value));
        }
    }
    (arg, None)
}

fn take_value<I>(flag: &str, inline_value: Option<&str>, iter: &mut I) -> Result<String, ArgError>
where
    I: Iterator<Item = String>,
{
    if let Some(val) = inline_value {
        if val.is_empty() {
            return Err(ArgError::MissingValue {
                flag: flag.to_owned(),
            });
        }
        return Ok(val.to_owned());
    }
    iter.next().ok_or_else(|| ArgError::MissingValue {
        flag: flag.to_owned(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_minimal_required_pair_with_defaults() {
        let outcome =
            parse_args(["--cert", "phone.pem", "--key", "phone.key"]).expect("valid minimal args");
        let ParseOutcome::Run(args) = outcome else {
            panic!("expected ParseOutcome::Run");
        };
        assert_eq!(
            args.identities,
            vec![IdentityPaths {
                cert: PathBuf::from("phone.pem"),
                key: PathBuf::from("phone.key"),
            }]
        );
        assert_eq!(args.listen, DEFAULT_LISTEN_ADDR);
        assert_eq!(args.device_name, "rustauto-desk");
        assert_eq!(args.device_brand, "rustauto");
        assert_eq!(args.video_path, None);
        assert!(!args.no_video);
        assert_eq!(args.fps, None);
        assert!(!args.verbose);
        assert!(!args.once);
    }

    #[test]
    fn parses_multiple_identities_in_order_and_all_flags() {
        let outcome = parse_args([
            "--cert",
            "first.pem",
            "--key",
            "first.key",
            "--cert=second.pem",
            "--key=second.key",
            "--listen",
            "0.0.0.0:6000",
            "--device-name",
            "Pixel Desk",
            "--device-brand",
            "Google",
            "--video",
            "clip.h264",
            "--no-video",
            "--fps=60",
            "--verbose",
            "--once",
        ])
        .expect("valid full args");

        let ParseOutcome::Run(args) = outcome else {
            panic!("expected ParseOutcome::Run");
        };
        assert_eq!(args.identities.len(), 2);
        assert_eq!(
            args.identities.first(),
            Some(&IdentityPaths {
                cert: PathBuf::from("first.pem"),
                key: PathBuf::from("first.key"),
            })
        );
        assert_eq!(
            args.identities.get(1),
            Some(&IdentityPaths {
                cert: PathBuf::from("second.pem"),
                key: PathBuf::from("second.key"),
            })
        );
        assert_eq!(
            args.listen,
            "0.0.0.0:6000".parse::<SocketAddr>().expect("addr")
        );
        assert_eq!(args.device_name, "Pixel Desk");
        assert_eq!(args.device_brand, "Google");
        assert_eq!(args.video_path, Some(PathBuf::from("clip.h264")));
        assert!(args.no_video);
        assert_eq!(args.fps, Some(60));
        assert!(args.verbose);
        assert!(args.once);
    }

    #[test]
    fn parses_help_flag() {
        assert_eq!(parse_args(["--help"]), Ok(ParseOutcome::Help));
        assert_eq!(parse_args(["-h"]), Ok(ParseOutcome::Help));
    }

    #[test]
    fn rejects_empty_args_and_missing_pairs() {
        assert_eq!(
            parse_args(Vec::<String>::new()),
            Err(ArgError::MissingIdentity)
        );
        assert_eq!(
            parse_args(["--cert", "only_cert.pem"]),
            Err(ArgError::MismatchedCertKey { certs: 1, keys: 0 })
        );
        assert_eq!(
            parse_args(["--key", "only_key.pem"]),
            Err(ArgError::MismatchedCertKey { certs: 0, keys: 1 })
        );
        assert_eq!(
            parse_args(["--cert", "a.pem", "--key", "a.key", "--cert", "b.pem",]),
            Err(ArgError::MismatchedCertKey { certs: 2, keys: 1 })
        );
    }

    #[test]
    fn rejects_missing_flag_values() {
        for flag in [
            "--cert",
            "--key",
            "--listen",
            "--device-name",
            "--device-brand",
            "--video",
            "--fps",
        ] {
            let err = parse_args([flag]).expect_err("missing value must error");
            assert_eq!(
                err,
                ArgError::MissingValue {
                    flag: flag.to_owned()
                }
            );
        }
        assert_eq!(
            parse_args(["--cert=", "--key=a.key"]),
            Err(ArgError::MissingValue {
                flag: "--cert".to_owned()
            })
        );
    }

    #[test]
    fn rejects_invalid_fps_values() {
        for bad in ["0", "-5", "abc"] {
            let err = parse_args(["--cert", "a.pem", "--key", "a.key", "--fps", bad])
                .expect_err("bad fps must error");
            assert!(
                matches!(err, ArgError::InvalidFps { ref value, .. } if value == bad),
                "unexpected error for --fps {bad}: {err:?}"
            );
        }
        assert_eq!(
            parse_args(["--cert", "a.pem", "--key", "a.key", "--no-video=true"]),
            Err(ArgError::UnexpectedArg {
                arg: "--no-video=true".to_owned()
            })
        );
    }

    #[test]
    fn rejects_invalid_listen_addr_and_unknown_args() {
        let err = parse_args([
            "--cert",
            "a.pem",
            "--key",
            "a.key",
            "--listen",
            "not-an-addr",
        ])
        .expect_err("bad listen addr must error");
        assert!(
            matches!(err, ArgError::InvalidListenAddr { ref value, .. } if value == "not-an-addr")
        );

        assert_eq!(
            parse_args(["--cert", "a.pem", "--key", "a.key", "--bogus"]),
            Err(ArgError::UnexpectedArg {
                arg: "--bogus".to_owned()
            })
        );
        assert_eq!(
            parse_args(["--cert", "a.pem", "--key", "a.key", "extra-positional"]),
            Err(ArgError::UnexpectedArg {
                arg: "extra-positional".to_owned()
            })
        );
        assert_eq!(
            parse_args(["--cert", "a.pem", "--key", "a.key", "--once=true"]),
            Err(ArgError::UnexpectedArg {
                arg: "--once=true".to_owned()
            })
        );
    }
}
