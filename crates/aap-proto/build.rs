//! Compiles the AAP `.proto` files with protox (pure Rust, no `protoc`
//! needed) and generates prost types into `OUT_DIR`.

use std::error::Error;

const PROTOS: &[&str] = &["proto/Wifi.proto", "proto/Navigation.proto"];

fn main() -> Result<(), Box<dyn Error>> {
    for proto in PROTOS {
        println!("cargo:rerun-if-changed={proto}");
    }
    let file_descriptors = protox::compile(PROTOS, ["proto"])?;
    prost_build::Config::new().compile_fds(file_descriptors)?;
    Ok(())
}
