//! Shared domain types for flux.
//!
//! This crate is the contract between flux's engine crates. It holds plain
//! data (no async; serde and serde_json, plus the Windows API bindings on
//! Windows, and `schemars` behind the `schema` feature)
//! so every crate can depend on it without pulling anything else in. There
//! are two exceptions to "no I/O": [`file_id`], the file identity every
//! crate that opens media files must agree on, and [`tool`], which only
//! builds a `std::process::Command`.
//!
//! - [`media`]: what a probe learns about a file (container, tracks, HDR, …).
//! - [`names`]: what a filename/folder parser guesses (title, year, SxxEyy, …).
//! - [`plan`]: client capabilities and the explainable playback plan.
//! - [`api`]: JSON shapes of the HTTP API shared by the server and the web client.
//! - [`agent`]: the agent contract (`flux.agent/1`): what flux's operations
//!   take and return over HTTP, the `flux` CLI and MCP. With the `schema`
//!   feature these types (and the ones they use) also derive JSON Schemas.
//! - [`file_id`]: which file a path or open handle names (Unix inodes, Windows file ids).
//! - [`tool`]: how every crate starts ffmpeg, ffprobe and other helpers.

pub mod agent;
pub mod api;
pub mod file_id;
pub mod media;
pub mod names;
pub mod plan;
pub mod tool;

pub use media::*;
pub use names::*;
pub use plan::*;

/// Candidate suffixes only. The photo probe verifies the container.
pub const PHOTO_EXTENSIONS: &[&str] = &[
    "jpg", "jpeg", "jpe", "jfif", "png", "webp", "gif", "bmp", "tif", "tiff", "heic", "heif",
];

pub fn is_photo_file(name: &str) -> bool {
    name.rsplit_once('.')
        .is_some_and(|(_, ext)| PHOTO_EXTENSIONS.iter().any(|e| e.eq_ignore_ascii_case(ext)))
}

/// Facts from a still image header. Only `taken` and the orientation are
/// kept from EXIF. The original file stays where the user put it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PhotoInfo {
    /// A directory listing only, before the header has been validated.
    pub pending: bool,
    pub format: &'static str,
    pub width: u32,
    pub height: u32,
    pub orientation: u8,
    /// Camera-local YYYYMMDDhhmmss, falling back to the file's UTC mtime.
    pub taken: i64,
    pub from_exif: bool,
}
