//! Formatting and summary reporting for desk-testing sessions.

use std::fmt::Write as _;
use std::net::SocketAddr;
use std::time::Duration;

use aap_core::control::VersionStatus;
use aap_core::session::{
    AudioStreamType, ChannelType, CloseCause, HeadUnitInfo, VideoConfigInfo, VideoFps,
    VideoResolution,
};
use aap_core::tls::ClientHelloInfo;

/// Status code reported by Google's DHU / head units when rejecting the phone
/// certificate in `AUTH_COMPLETE`.
pub const AUTH_STATUS_CERT_REJECTED: i32 = -3;

/// One recorded `VIDEO_FOCUS_INDICATION` event for `SESSION SUMMARY`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VideoFocusRecord {
    /// Raw `VideoFocusMode.Enum` value (`1` = FOCUSED, `2` = UNFOCUSED).
    pub mode: i32,
    /// Whether the head unit marked the indication as `unrequested`.
    pub unrequested: bool,
}

/// Summary of video channel negotiation, focus changes, and streaming stats.
#[derive(Debug, Clone, Default)]
pub struct VideoSummary {
    /// Logical AAP channel id of the video channel, if advertised.
    pub channel: Option<u8>,
    /// Raw `AVChannelSetupStatus.Enum` value from `SETUP_RESPONSE` (`2` = OK).
    pub setup_status: Option<i32>,
    /// Effective `max_unacked` credit window (`>= 1` once setup succeeded).
    pub max_unacked: Option<u32>,
    /// Zero-based index of the video config sent in `SETUP_REQUEST`.
    pub chosen_config_index: Option<u32>,
    /// Chosen video configuration advertised by the head unit.
    pub chosen_config: Option<VideoConfigInfo>,
    /// Effective streaming FPS used by the producer, if streaming was enabled.
    pub streaming_fps: Option<u32>,
    /// Sequence of `VIDEO_FOCUS_INDICATION` events received from the head unit.
    pub focus_changes: Vec<VideoFocusRecord>,
    /// Total video frames (`AV_MEDIA_WITH_TIMESTAMP_INDICATION`) sent.
    pub frames_sent: u64,
    /// Codec config messages (`AV_MEDIA_INDICATION`, SPS/PPS) sent. Each
    /// uses a credit, so ACKs should cover frames plus codec configs.
    pub codec_configs_sent: u64,
    /// Total frames acknowledged across matching `AV_MEDIA_ACK_INDICATION`s.
    pub acks_received: u64,
    /// In-flight frames at session end.
    pub in_flight_now: u32,
    /// Peak in-flight frames observed during the session.
    pub in_flight_max: u32,
    /// Average send rate in frames per second across the streaming interval.
    pub send_rate_fps: Option<f64>,
    /// Elapsed time from the first `START_INDICATION` to the first matching ACK.
    pub start_to_first_ack: Option<Duration>,
}

/// Summary of all protocol observations captured during a single TCP session.
#[derive(Debug, Clone)]
pub struct SessionSummary {
    /// Peer socket address of the connected head unit.
    pub peer_addr: SocketAddr,
    /// Zero-based phone identity index used for this session.
    pub identity_index: usize,
    /// Label of the phone identity used for this session.
    pub identity_label: String,
    /// X.509 version of the identity's leaf certificate.
    pub identity_x509_version: u32,
    /// Whether the session reached [`aap_core::session::SessionState::Ready`].
    pub reached_ready: bool,
    /// Version requested by the head unit (`(major, minor)`), if received.
    pub version_request: Option<(u16, u16)>,
    /// Version response sent by the phone (`(major, minor, status)`), if sent.
    pub version_response: Option<(u16, u16, VersionStatus)>,
    /// TLS `ClientHello` metadata observed from the head unit, if received.
    pub client_hello: Option<ClientHelloInfo>,
    /// Raw status code from `AUTH_COMPLETE`, if received.
    pub auth_complete_status: Option<i32>,
    /// Parsed `SERVICE_DISCOVERY_RESPONSE`, if received.
    pub head_unit: Option<HeadUnitInfo>,
    /// Raw `(channel_id, status)` pairs from every `CHANNEL_OPEN_RESPONSE`.
    pub channel_open_responses: Vec<(u8, i32)>,
    /// Video channel setup, focus, and streaming telemetry.
    pub video: VideoSummary,
    /// Timestamps carried in head-unit-initiated `PING_REQUEST` messages.
    pub hu_ping_timestamps: Vec<i64>,
    /// `(timestamp, rtt)` measurements for phone-initiated pings answered by the head unit.
    pub our_ping_rtts: Vec<(i64, Duration)>,
    /// Reason the session ended.
    pub close_cause: CloseCause,
}

impl SessionSummary {
    /// Formats a self-contained `SESSION SUMMARY` block suitable for copying
    /// into a review or issue report.
    #[must_use]
    pub fn render(&self) -> String {
        let mut out = String::new();
        let _ = writeln!(
            out,
            "==================== SESSION SUMMARY ===================="
        );
        let _ = writeln!(out, "Peer:             {}", self.peer_addr);
        let _ = writeln!(
            out,
            "Identity:         #{} {} (X.509 v{})",
            self.identity_index, self.identity_label, self.identity_x509_version
        );
        let _ = writeln!(
            out,
            "Reached Ready:    {}",
            if self.reached_ready { "yes" } else { "no" }
        );

        match self.version_request {
            Some((maj, min)) => {
                let _ = writeln!(out, "Version request:  {maj}.{min}");
            }
            None => {
                let _ = writeln!(out, "Version request:  <none>");
            }
        }

        match self.version_response {
            Some((maj, min, status)) => {
                let _ = writeln!(
                    out,
                    "Version response: {maj}.{min} ({status:?}, 0x{:04x})",
                    status.to_wire()
                );
            }
            None => {
                let _ = writeln!(out, "Version response: <none>");
            }
        }

        match &self.client_hello {
            Some(ch) => {
                let _ = writeln!(out, "ClientHello:");
                let _ = writeln!(
                    out,
                    "  server_name:       {}",
                    ch.server_name.as_deref().unwrap_or("<none>")
                );
                let _ = writeln!(
                    out,
                    "  cipher_suites ({}): {}",
                    ch.cipher_suites.len(),
                    format_iana_list(&ch.cipher_suites)
                );
                let _ = writeln!(
                    out,
                    "  signature_schemes ({}): {}",
                    ch.signature_schemes.len(),
                    format_iana_list(&ch.signature_schemes)
                );
            }
            None => {
                let _ = writeln!(out, "ClientHello:      <none>");
            }
        }

        match self.auth_complete_status {
            Some(status) => {
                let _ = writeln!(out, "Auth complete:    {}", format_auth_status(status));
            }
            None => {
                let _ = writeln!(out, "Auth complete:    <none>");
            }
        }

        match &self.head_unit {
            Some(hu) => {
                let _ = writeln!(out, "HeadUnitInfo:");
                let _ = writeln!(out, "  name:             {}", hu.name);
                let _ = writeln!(out, "  manufacturer:     {}", hu.manufacturer);
                let _ = writeln!(out, "  model:            {}", hu.model);
                let _ = writeln!(out, "  car_model:        {}", hu.car_model);
                let _ = writeln!(out, "  car_year:         {}", hu.car_year);
                let _ = writeln!(out, "  car_serial:       {}", hu.car_serial);
                let _ = writeln!(out, "  left_hand_drive:  {}", hu.left_hand_drive);
                let _ = writeln!(out, "  sw_build:         {}", hu.sw_build);
                let _ = writeln!(out, "  sw_version:       {}", hu.sw_version);
                let _ = writeln!(
                    out,
                    "  native_media_vr:  {}",
                    hu.can_play_native_media_during_vr
                );
                let _ = writeln!(out, "  hide_clock:       {:?}", hu.hide_clock);
                let _ = writeln!(out, "  channels ({}):", hu.channels.len());
                for ch in &hu.channels {
                    let _ = writeln!(out, "    ch {}: {}", ch.id, format_channel_type(&ch.kind));
                    for (idx, vc) in ch.video_configs.iter().enumerate() {
                        let _ = writeln!(
                            out,
                            "      video_config[{idx}]: {}",
                            format_video_config(vc)
                        );
                    }
                }
            }
            None => {
                let _ = writeln!(out, "HeadUnitInfo:     <none>");
            }
        }

        if self.channel_open_responses.is_empty() {
            let _ = writeln!(out, "Channel open:     <none>");
        } else {
            let _ = writeln!(out, "Channel open ({}):", self.channel_open_responses.len());
            for &(ch, status) in &self.channel_open_responses {
                let _ = writeln!(out, "  ch {ch}: {}", format_channel_open_status(status));
            }
        }

        self.render_video(&mut out);

        let _ = writeln!(out, "Pings:");
        if self.hu_ping_timestamps.is_empty() {
            let _ = writeln!(out, "  head unit timestamps: <none>");
        } else {
            let ts_list: Vec<String> = self
                .hu_ping_timestamps
                .iter()
                .map(ToString::to_string)
                .collect();
            let _ = writeln!(
                out,
                "  head unit timestamps ({}): {}",
                ts_list.len(),
                ts_list.join(", ")
            );
        }
        if self.our_ping_rtts.is_empty() {
            let _ = writeln!(out, "  our ping RTTs:        <none>");
        } else {
            let rtt_list: Vec<String> = self
                .our_ping_rtts
                .iter()
                .map(|(ts, rtt)| format!("ts={ts} {:.2}ms", rtt.as_secs_f64() * 1000.0))
                .collect();
            let _ = writeln!(
                out,
                "  our ping RTTs ({}): {}",
                rtt_list.len(),
                rtt_list.join(", ")
            );
        }

        let _ = writeln!(
            out,
            "Close cause:      {}",
            format_close_cause(&self.close_cause)
        );
        let _ = write!(
            out,
            "========================================================="
        );
        out
    }

    fn render_video(&self, out: &mut String) {
        let v = &self.video;
        if v.channel.is_none()
            && v.setup_status.is_none()
            && v.focus_changes.is_empty()
            && v.frames_sent == 0
        {
            let _ = writeln!(out, "Video:            <none>");
            return;
        }

        let _ = writeln!(out, "Video:");
        match v.channel {
            Some(ch) => {
                let _ = writeln!(out, "  channel:            {ch}");
            }
            None => {
                let _ = writeln!(out, "  channel:            <none>");
            }
        }
        match v.setup_status {
            Some(st) => {
                let _ = writeln!(
                    out,
                    "  setup status:       {}",
                    format_video_setup_status(st)
                );
            }
            None => {
                let _ = writeln!(out, "  setup status:       <none>");
            }
        }
        match v.max_unacked {
            Some(m) => {
                let _ = writeln!(out, "  max_unacked:        {m}");
            }
            None => {
                let _ = writeln!(out, "  max_unacked:        <none>");
            }
        }
        match (v.chosen_config_index, &v.chosen_config) {
            (Some(idx), Some(cfg)) => {
                let _ = writeln!(
                    out,
                    "  chosen config:      [{idx}] {}",
                    format_video_config(cfg)
                );
            }
            (None, Some(cfg)) => {
                let _ = writeln!(out, "  chosen config:      {}", format_video_config(cfg));
            }
            (Some(idx), None) => {
                let _ = writeln!(out, "  chosen config:      [{idx}]");
            }
            (None, None) => {
                let _ = writeln!(out, "  chosen config:      <none>");
            }
        }
        if let Some(fps) = v.streaming_fps {
            let _ = writeln!(out, "  streaming fps:      {fps}");
        }
        if v.focus_changes.is_empty() {
            let _ = writeln!(out, "  focus changes:      <none>");
        } else {
            let items: Vec<String> = v
                .focus_changes
                .iter()
                .map(|fc| {
                    format!(
                        "{} (unrequested={})",
                        format_video_focus_mode(fc.mode),
                        fc.unrequested
                    )
                })
                .collect();
            let _ = writeln!(
                out,
                "  focus changes ({}):  {}",
                items.len(),
                items.join(", ")
            );
        }
        let _ = writeln!(out, "  frames sent:        {}", v.frames_sent);
        let _ = writeln!(out, "  codec configs sent: {}", v.codec_configs_sent);
        let _ = writeln!(out, "  ACKs received:      {}", v.acks_received);
        let _ = writeln!(
            out,
            "  in-flight:          now={}, max={}",
            v.in_flight_now, v.in_flight_max
        );
        match v.send_rate_fps {
            Some(rate) => {
                let _ = writeln!(out, "  send rate:          {rate:.1} fps");
            }
            None => {
                let _ = writeln!(out, "  send rate:          <none>");
            }
        }
        match v.start_to_first_ack {
            Some(dur) => {
                let _ = writeln!(
                    out,
                    "  START -> first ACK: {:.2}ms",
                    dur.as_secs_f64() * 1000.0
                );
            }
            None => {
                let _ = writeln!(out, "  START -> first ACK: <none>");
            }
        }
    }
}

/// Formats an `AVChannelSetupStatus.Enum` value (`2` = OK, `1` = FAIL, `0` = NONE).
#[must_use]
pub fn format_video_setup_status(status: i32) -> String {
    match status {
        0 => "NONE (status 0)".to_owned(),
        1 => "FAIL (status 1)".to_owned(),
        2 => "OK (status 2)".to_owned(),
        other => format!("status {other}"),
    }
}

/// Formats a `VideoFocusMode.Enum` value (`1` = FOCUSED, `2` = UNFOCUSED).
#[must_use]
pub fn format_video_focus_mode(mode: i32) -> String {
    match mode {
        0 => "NONE (0)".to_owned(),
        1 => "FOCUSED".to_owned(),
        2 => "UNFOCUSED".to_owned(),
        other => format!("UNKNOWN({other})"),
    }
}

/// Formats an `AUTH_COMPLETE` status integer, spelling out status `-3`.
#[must_use]
pub fn format_auth_status(status: i32) -> String {
    match status {
        0 => "OK (status 0)".to_owned(),
        AUTH_STATUS_CERT_REJECTED => "head unit rejected this certificate (status -3)".to_owned(),
        1 => "FAIL (status 1)".to_owned(),
        other => format!("FAILED (status {other})"),
    }
}

/// Formats a `CHANNEL_OPEN_RESPONSE` status integer.
#[must_use]
pub fn format_channel_open_status(status: i32) -> String {
    match status {
        0 => "OK (status 0)".to_owned(),
        1 => "FAIL (status 1)".to_owned(),
        other => format!("status {other}"),
    }
}

/// Formats a [`CloseCause`], using the explicit certificate-rejection wording
/// when `AUTH_COMPLETE` returned status `-3`.
#[must_use]
pub fn format_close_cause(cause: &CloseCause) -> String {
    match cause {
        CloseCause::AuthFailed {
            status: AUTH_STATUS_CERT_REJECTED,
        } => "head unit rejected this certificate (status -3)".to_owned(),
        other => other.to_string(),
    }
}

/// Formats a list of `(iana_id, name)` entries from [`ClientHelloInfo`].
#[must_use]
pub fn format_iana_list(items: &[(u16, String)]) -> String {
    if items.is_empty() {
        return "<none>".to_owned();
    }
    items
        .iter()
        .map(|(id, name)| format!("{name} (0x{id:04x})"))
        .collect::<Vec<_>>()
        .join(", ")
}

/// Formats a [`ChannelType`] for human-readable logs and summaries.
#[must_use]
pub fn format_channel_type(kind: &ChannelType) -> String {
    match kind {
        ChannelType::Sensor => "Sensor".to_owned(),
        ChannelType::Video => "Video".to_owned(),
        ChannelType::Audio { audio_type } => match audio_type {
            Some(stream_type) => format!("Audio({})", format_audio_stream_type(*stream_type)),
            None => "Audio".to_owned(),
        },
        ChannelType::Input => "Input".to_owned(),
        ChannelType::AvInput => "AvInput".to_owned(),
        ChannelType::Bluetooth => "Bluetooth".to_owned(),
        ChannelType::Navigation => "Navigation".to_owned(),
        ChannelType::MediaInfo => "MediaInfo".to_owned(),
        ChannelType::VendorExtension { name } => format!("VendorExtension({name:?})"),
        ChannelType::Wifi => "Wifi".to_owned(),
        ChannelType::Unknown { detail } => format!("Unknown ({detail})"),
    }
}

/// Formats an [`AudioStreamType`].
#[must_use]
pub fn format_audio_stream_type(stream_type: AudioStreamType) -> String {
    match stream_type {
        AudioStreamType::Speech => "Speech".to_owned(),
        AudioStreamType::System => "System".to_owned(),
        AudioStreamType::Media => "Media".to_owned(),
        AudioStreamType::Alarm => "Alarm".to_owned(),
        AudioStreamType::Unknown(raw) => format!("Unknown({raw})"),
    }
}

/// Returns the raw protobuf `VideoResolution.Enum` wire integer for a [`VideoResolution`].
#[must_use]
pub const fn video_resolution_raw(res: VideoResolution) -> i32 {
    match res {
        VideoResolution::R480p => 1,
        VideoResolution::R720p => 2,
        VideoResolution::R1080p => 3,
        VideoResolution::R1440p => 4,
        VideoResolution::R720pPortrait => 5,
        VideoResolution::R1080pPortrait => 6,
        VideoResolution::R1080pPortraitAlt => 7,
        VideoResolution::Unknown(raw) => raw,
    }
}

/// Returns the raw protobuf `VideoFPS.Enum` wire integer for a [`VideoFps`].
#[must_use]
pub const fn video_fps_raw(fps: VideoFps) -> i32 {
    match fps {
        VideoFps::Fps30 => 1,
        VideoFps::Fps60 => 2,
        VideoFps::Unknown(raw) => raw,
    }
}

/// Formats one [`VideoConfigInfo`] including its raw resolution enum value,
/// fps, margins, dpi, and optional additional depth.
#[must_use]
pub fn format_video_config(cfg: &VideoConfigInfo) -> String {
    let raw_res = video_resolution_raw(cfg.resolution);
    let dims = match cfg.resolution.dimensions() {
        Some((w, h)) => format!(", {w}x{h}"),
        None => String::new(),
    };
    let raw_fps = video_fps_raw(cfg.fps);
    let fps_hz = match cfg.fps.as_u32() {
        Some(hz) => format!(", {hz}fps"),
        None => String::new(),
    };
    format!(
        "resolution={:?} (raw={raw_res}{dims}), fps={:?} (raw={raw_fps}{fps_hz}), margins={}x{}, dpi={}, additional_depth={:?}",
        cfg.resolution, cfg.fps, cfg.margin_width, cfg.margin_height, cfg.dpi, cfg.additional_depth
    )
}
