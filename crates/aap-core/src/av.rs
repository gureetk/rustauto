//! AV channel (video/audio) message encoding and decoding.
//!
//! Every AV channel-specific message payload starts with a big-endian `u16`
//! message id from `Wifi.proto`'s `AVChannelMessage.Enum`:
//! - `0x0000` (`AV_MEDIA_WITH_TIMESTAMP_INDICATION`): big-endian `u64`
//!   timestamp in microseconds followed by raw media bytes (e.g. H.264 Annex B
//!   access unit).
//! - `0x0001` (`AV_MEDIA_INDICATION`): raw media/codec-config bytes with no
//!   timestamp (e.g. SPS/PPS).
//! - `0x8000`..=`0x8008`: `prost`-encoded protobuf messages from
//!   [`aap_proto::wifi`].
//! - `0x8009` and `0x800A` (UI config): protobuf kept as raw bytes.
//!
//! Pure encode/decode only; video protocol state lives in [`crate::video`].
//! Decoding is total: truncated headers, short timestamp payloads, and
//! malformed protobufs return [`SessionError::Decode`] and never panic.

use aap_proto::wifi;
use bytes::{BufMut, Bytes, BytesMut};
use prost::Message as ProstMessage;

use crate::error::SessionError;

/// Wire message ids for AAP AV channel-specific messages (`AVChannelMessage.Enum`).
pub mod msg_id {
    /// Media payload prefixed with a big-endian `u64` microsecond timestamp.
    pub const AV_MEDIA_WITH_TIMESTAMP_INDICATION: u16 = 0x0000;
    /// Media/codec-config payload with no timestamp.
    pub const AV_MEDIA_INDICATION: u16 = 0x0001;
    /// Phone -> head unit AV channel setup request (`AVChannelSetupRequest`).
    pub const SETUP_REQUEST: u16 = 0x8000;
    /// Phone -> head unit AV stream start indication (`AVChannelStartIndication`).
    pub const START_INDICATION: u16 = 0x8001;
    /// Phone -> head unit AV stream stop indication (`AVChannelStopIndication`).
    pub const STOP_INDICATION: u16 = 0x8002;
    /// Head unit -> phone AV channel setup response (`AVChannelSetupResponse`).
    pub const SETUP_RESPONSE: u16 = 0x8003;
    /// Head unit -> phone media credit acknowledgement (`AVMediaAckIndication`).
    pub const AV_MEDIA_ACK_INDICATION: u16 = 0x8004;
    /// Phone -> head unit video focus request (`VideoFocusRequest`).
    pub const VIDEO_FOCUS_REQUEST: u16 = 0x8007;
    /// Head unit -> phone video focus state indication (`VideoFocusIndication`).
    pub const VIDEO_FOCUS_INDICATION: u16 = 0x8008;
    /// Head unit -> phone: the margins and insets to draw with (`UiConfig`).
    pub const UPDATE_UI_CONFIG_REQUEST: u16 = 0x8009;
    /// Phone -> head unit: the `UiConfig` now in use, answering the request.
    pub const UPDATE_UI_CONFIG_REPLY: u16 = 0x800a;
}

/// Media codec types (`MediaCodecType`) carried in field 1 of the AV channel
/// `SETUP_REQUEST` (`0x8000`).
///
/// The vendored `Wifi.proto` names that field `config_index`, but on the wire
/// it is a required enum giving the codec the phone will send. The DHU rejects
/// any value it does not recognise (including `0`) with "Can't parse message
/// of type gal.Setup because it is missing required fields". Values are from
/// public protocol notes (openauto-prodigy and headswap docs).
pub mod media_codec {
    /// Raw PCM audio.
    pub const AUDIO_PCM: u32 = 1;
    /// AAC-LC audio.
    pub const AUDIO_AAC_LC: u32 = 2;
    /// H.264 Baseline Profile video.
    pub const VIDEO_H264_BP: u32 = 3;
    /// AAC-LC audio in ADTS framing.
    pub const AUDIO_AAC_LC_ADTS: u32 = 4;
    /// H.265 (HEVC) video.
    pub const VIDEO_H265: u32 = 7;
}

/// `VideoFocusMode` 3: the head unit shows its own screen only for a moment
/// (native, transient) and gives the screen back by itself.
pub const NATIVE_TRANSIENT: i32 = 3;

/// How the head unit's `VideoFocusMode` value should be treated.
///
/// The vendored `Wifi.proto` only names `FOCUSED = 1` and `UNFOCUSED = 2`;
/// the head unit also sends `3` (native, transient) and `4` (projected,
/// without input focus). Seen from the DHU: modes 1 and 4.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum FocusKind {
    /// The phone's projection is on screen (`1` projected, `4` projected
    /// without input focus): stream video.
    Projected,
    /// The head unit's own UI is on screen (`2` native, `3` native
    /// transient): pause video.
    Native,
    /// Any other value (`0` or unknown): ignored.
    Unknown,
}

impl FocusKind {
    /// Classifies a raw `VideoFocusMode` value.
    #[must_use]
    pub const fn from_mode(mode: i32) -> Self {
        match mode {
            1 | 4 => Self::Projected,
            2 | NATIVE_TRANSIENT => Self::Native,
            _ => Self::Unknown,
        }
    }
}

/// Typed AAP AV channel-specific message.
#[derive(Debug, Clone, PartialEq)]
pub enum AvMessage {
    /// `AV_MEDIA_WITH_TIMESTAMP_INDICATION` (`0x0000`): big-endian `u64`
    /// timestamp in microseconds followed by the Annex B access unit.
    MediaWithTimestamp {
        /// Monotonic presentation timestamp in microseconds.
        timestamp_us: u64,
        /// Raw Annex B access unit bytes.
        data: Bytes,
    },
    /// `AV_MEDIA_INDICATION` (`0x0001`): Annex B codec config (SPS/PPS) with no timestamp.
    MediaIndication {
        /// Raw Annex B bytes.
        data: Bytes,
    },
    /// `SETUP_REQUEST` (`0x8000`).
    SetupRequest(wifi::AvChannelSetupRequest),
    /// `START_INDICATION` (`0x8001`).
    StartIndication(wifi::AvChannelStartIndication),
    /// `STOP_INDICATION` (`0x8002`).
    StopIndication(wifi::AvChannelStopIndication),
    /// `SETUP_RESPONSE` (`0x8003`).
    SetupResponse(wifi::AvChannelSetupResponse),
    /// `AV_MEDIA_ACK_INDICATION` (`0x8004`).
    MediaAck(wifi::AvMediaAckIndication),
    /// `VIDEO_FOCUS_REQUEST` (`0x8007`).
    VideoFocusRequest(wifi::VideoFocusRequest),
    /// `VIDEO_FOCUS_INDICATION` (`0x8008`).
    VideoFocusIndication(wifi::VideoFocusIndication),
    /// `UPDATE_UI_CONFIG_REQUEST` (`0x8009`), as raw protobuf.
    UpdateUiConfigRequest(Bytes),
    /// `UPDATE_UI_CONFIG_REPLY` (`0x800A`), as raw protobuf.
    UpdateUiConfigReply(Bytes),
    /// Any unrecognized 16-bit AV message id and its raw trailing payload.
    Unknown {
        /// Raw 16-bit big-endian message id.
        id: u16,
        /// Raw bytes following the 2-byte message id.
        payload: Bytes,
    },
}

impl AvMessage {
    /// Returns the 16-bit wire message id for this message.
    #[must_use]
    pub const fn id(&self) -> u16 {
        match self {
            Self::MediaWithTimestamp { .. } => msg_id::AV_MEDIA_WITH_TIMESTAMP_INDICATION,
            Self::MediaIndication { .. } => msg_id::AV_MEDIA_INDICATION,
            Self::SetupRequest(_) => msg_id::SETUP_REQUEST,
            Self::StartIndication(_) => msg_id::START_INDICATION,
            Self::StopIndication(_) => msg_id::STOP_INDICATION,
            Self::SetupResponse(_) => msg_id::SETUP_RESPONSE,
            Self::MediaAck(_) => msg_id::AV_MEDIA_ACK_INDICATION,
            Self::VideoFocusRequest(_) => msg_id::VIDEO_FOCUS_REQUEST,
            Self::VideoFocusIndication(_) => msg_id::VIDEO_FOCUS_INDICATION,
            Self::UpdateUiConfigRequest(_) => msg_id::UPDATE_UI_CONFIG_REQUEST,
            Self::UpdateUiConfigReply(_) => msg_id::UPDATE_UI_CONFIG_REPLY,
            Self::Unknown { id, .. } => *id,
        }
    }

    /// Encodes this message into its plaintext wire payload (2-byte big-endian
    /// message id followed by the message body).
    #[must_use]
    pub fn encode(&self) -> Bytes {
        encode(self)
    }

    /// Decodes a plaintext wire payload (starting with the big-endian `u16`
    /// message id) into a typed [`AvMessage`].
    pub fn decode(bytes: &[u8]) -> Result<Self, SessionError> {
        decode(bytes)
    }
}

/// Whether an encoded message carries media: a frame or codec config.
#[must_use]
pub(crate) fn is_media(payload: &[u8]) -> bool {
    let [hi, lo, ..] = payload else {
        return false;
    };
    matches!(
        u16::from_be_bytes([*hi, *lo]),
        msg_id::AV_MEDIA_WITH_TIMESTAMP_INDICATION | msg_id::AV_MEDIA_INDICATION
    )
}

/// Encodes an [`AvMessage`] into its plaintext wire payload (2-byte big-endian
/// message id followed by the message body).
#[must_use]
pub fn encode(msg: &AvMessage) -> Bytes {
    match msg {
        AvMessage::MediaWithTimestamp { timestamp_us, data } => {
            let cap = 10usize.saturating_add(data.len());
            let mut buf = BytesMut::with_capacity(cap);
            buf.put_u16(msg_id::AV_MEDIA_WITH_TIMESTAMP_INDICATION);
            buf.put_u64(*timestamp_us);
            buf.put_slice(data);
            buf.freeze()
        }
        AvMessage::MediaIndication { data } => {
            let cap = 2usize.saturating_add(data.len());
            let mut buf = BytesMut::with_capacity(cap);
            buf.put_u16(msg_id::AV_MEDIA_INDICATION);
            buf.put_slice(data);
            buf.freeze()
        }
        AvMessage::SetupRequest(proto) => encode_proto(msg_id::SETUP_REQUEST, proto),
        AvMessage::StartIndication(proto) => encode_proto(msg_id::START_INDICATION, proto),
        AvMessage::StopIndication(proto) => encode_proto(msg_id::STOP_INDICATION, proto),
        AvMessage::SetupResponse(proto) => encode_proto(msg_id::SETUP_RESPONSE, proto),
        AvMessage::MediaAck(proto) => encode_proto(msg_id::AV_MEDIA_ACK_INDICATION, proto),
        AvMessage::VideoFocusRequest(proto) => encode_proto(msg_id::VIDEO_FOCUS_REQUEST, proto),
        AvMessage::VideoFocusIndication(proto) => {
            encode_proto(msg_id::VIDEO_FOCUS_INDICATION, proto)
        }
        AvMessage::UpdateUiConfigRequest(payload) => {
            encode_raw(msg_id::UPDATE_UI_CONFIG_REQUEST, payload)
        }
        AvMessage::UpdateUiConfigReply(payload) => {
            encode_raw(msg_id::UPDATE_UI_CONFIG_REPLY, payload)
        }
        AvMessage::Unknown { id, payload } => encode_raw(*id, payload),
    }
}

fn encode_raw(id: u16, payload: &[u8]) -> Bytes {
    let mut buf = BytesMut::with_capacity(2usize.saturating_add(payload.len()));
    buf.put_u16(id);
    buf.put_slice(payload);
    buf.freeze()
}

/// Decodes a plaintext AV channel message payload (2-byte big-endian message id
/// followed by body bytes) into a typed [`AvMessage`].
///
/// Total and panic-free: truncated headers, short timestamp payloads, and
/// malformed protobuf payloads return [`SessionError::Decode`]. Unknown message
/// ids are returned as [`AvMessage::Unknown`] so the video layer can log and
/// ignore them.
pub fn decode(bytes: &[u8]) -> Result<AvMessage, SessionError> {
    let [id_hi, id_lo, body @ ..] = bytes else {
        return Err(SessionError::Decode {
            id: None,
            detail: format!(
                "AV message shorter than 2-byte message id ({} bytes)",
                bytes.len()
            ),
        });
    };
    let id = u16::from_be_bytes([*id_hi, *id_lo]);

    match id {
        msg_id::AV_MEDIA_WITH_TIMESTAMP_INDICATION => {
            let [t0, t1, t2, t3, t4, t5, t6, t7, data @ ..] = body else {
                return Err(SessionError::Decode {
                    id: Some(id),
                    detail: format!(
                        "AV_MEDIA_WITH_TIMESTAMP_INDICATION shorter than 8-byte timestamp ({} body bytes)",
                        body.len()
                    ),
                });
            };
            let timestamp_us = u64::from_be_bytes([*t0, *t1, *t2, *t3, *t4, *t5, *t6, *t7]);
            Ok(AvMessage::MediaWithTimestamp {
                timestamp_us,
                data: Bytes::copy_from_slice(data),
            })
        }
        msg_id::AV_MEDIA_INDICATION => Ok(AvMessage::MediaIndication {
            data: Bytes::copy_from_slice(body),
        }),
        msg_id::SETUP_REQUEST => Ok(AvMessage::SetupRequest(decode_proto_non_empty(id, body)?)),
        msg_id::START_INDICATION => Ok(AvMessage::StartIndication(decode_proto_non_empty(
            id, body,
        )?)),
        msg_id::STOP_INDICATION => Ok(AvMessage::StopIndication(decode_proto(id, body)?)),
        msg_id::SETUP_RESPONSE => Ok(AvMessage::SetupResponse(decode_proto_non_empty(id, body)?)),
        msg_id::AV_MEDIA_ACK_INDICATION => {
            Ok(AvMessage::MediaAck(decode_proto_non_empty(id, body)?))
        }
        msg_id::VIDEO_FOCUS_REQUEST => Ok(AvMessage::VideoFocusRequest(decode_proto_non_empty(
            id, body,
        )?)),
        msg_id::VIDEO_FOCUS_INDICATION => Ok(AvMessage::VideoFocusIndication(
            decode_proto_non_empty(id, body)?,
        )),
        msg_id::UPDATE_UI_CONFIG_REQUEST => Ok(AvMessage::UpdateUiConfigRequest(
            Bytes::copy_from_slice(body),
        )),
        msg_id::UPDATE_UI_CONFIG_REPLY => {
            Ok(AvMessage::UpdateUiConfigReply(Bytes::copy_from_slice(body)))
        }
        other => Ok(AvMessage::Unknown {
            id: other,
            payload: Bytes::copy_from_slice(body),
        }),
    }
}

fn encode_proto<T: ProstMessage>(id: u16, proto: &T) -> Bytes {
    let mut buf = BytesMut::with_capacity(2usize.saturating_add(proto.encoded_len()));
    buf.put_u16(id);
    proto.encode_raw(&mut buf);
    buf.freeze()
}

fn decode_proto_non_empty<T: ProstMessage + Default>(
    id: u16,
    body: &[u8],
) -> Result<T, SessionError> {
    if body.is_empty() {
        return Err(SessionError::Decode {
            id: Some(id),
            detail: "empty protobuf payload for AV message with required fields".to_owned(),
        });
    }
    decode_proto(id, body)
}

fn decode_proto<T: ProstMessage + Default>(id: u16, body: &[u8]) -> Result<T, SessionError> {
    T::decode(body).map_err(|err| SessionError::Decode {
        id: Some(id),
        detail: err.to_string(),
    })
}

#[cfg(test)]
mod tests {
    use aap_proto::wifi;

    use super::*;

    #[test]
    fn wire_layout_media_with_timestamp_and_media_indication() {
        let ts = 0x0102_0304_0506_0708u64;
        let nal = Bytes::from_static(&[0x00, 0x00, 0x00, 0x01, 0x65, 0x88]);
        let with_ts = AvMessage::MediaWithTimestamp {
            timestamp_us: ts,
            data: nal.clone(),
        };
        let wire = encode(&with_ts);
        assert_eq!(
            &wire[..],
            &[
                0x00, 0x00, // msg id 0x0000
                0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, // BE u64 timestamp_us
                0x00, 0x00, 0x00, 0x01, 0x65, 0x88, // payload
            ]
        );
        assert_eq!(decode(&wire).expect("decodes"), with_ts);

        let ind = AvMessage::MediaIndication { data: nal };
        let wire_ind = encode(&ind);
        assert_eq!(
            &wire_ind[..],
            &[0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x65, 0x88]
        );
        assert_eq!(decode(&wire_ind).expect("decodes"), ind);
    }

    #[test]
    fn round_trip_all_av_messages() {
        let cases = vec![
            AvMessage::MediaWithTimestamp {
                timestamp_us: 0,
                data: Bytes::new(),
            },
            AvMessage::MediaWithTimestamp {
                timestamp_us: 1_234_567_890,
                data: Bytes::from_static(&[0, 0, 1, 0x41, 0x9a]),
            },
            AvMessage::MediaIndication { data: Bytes::new() },
            AvMessage::MediaIndication {
                data: Bytes::from_static(&[0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xce]),
            },
            AvMessage::SetupRequest(wifi::AvChannelSetupRequest { config_index: 0 }),
            AvMessage::SetupRequest(wifi::AvChannelSetupRequest { config_index: 2 }),
            AvMessage::StartIndication(wifi::AvChannelStartIndication {
                session: 1,
                config: 0,
            }),
            AvMessage::StopIndication(wifi::AvChannelStopIndication {}),
            AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
                media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
                max_unacked: 4,
                configs: vec![0, 1],
            }),
            AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
                media_status: wifi::av_channel_setup_status::Enum::Fail as i32,
                max_unacked: 0,
                configs: Vec::new(),
            }),
            AvMessage::MediaAck(wifi::AvMediaAckIndication {
                session: 7,
                value: 3,
            }),
            AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
                disp_index: None,
                focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
                focus_reason: wifi::video_focus_reason::Enum::None as i32,
            }),
            AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
                disp_index: Some(0),
                focus_mode: wifi::video_focus_mode::Enum::Unfocused as i32,
                focus_reason: wifi::video_focus_reason::Enum::Unk1 as i32,
            }),
            AvMessage::VideoFocusIndication(wifi::VideoFocusIndication {
                focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
                unrequested: false,
            }),
            AvMessage::VideoFocusIndication(wifi::VideoFocusIndication {
                focus_mode: wifi::video_focus_mode::Enum::Unfocused as i32,
                unrequested: true,
            }),
            AvMessage::Unknown {
                id: 0x8005,
                payload: Bytes::from_static(&[0xDE, 0xAD]),
            },
        ];

        for msg in cases {
            let wire = msg.encode();
            let decoded = AvMessage::decode(&wire).expect("valid AV message decodes");
            assert_eq!(decoded.id(), msg.id());
            assert_eq!(decoded, msg);
        }
    }

    #[test]
    fn decode_rejects_short_headers_and_short_timestamps() {
        for input in [&[][..], &[0x80][..]] {
            let err = decode(input).expect_err("must reject <2 bytes");
            assert!(matches!(err, SessionError::Decode { id: None, .. }));
        }

        // AV_MEDIA_WITH_TIMESTAMP_INDICATION requires at least 8 bytes after the 2-byte id.
        for body_len in 0usize..8 {
            let mut raw = vec![0x00, 0x00];
            raw.resize(2 + body_len, 0xAB);
            let err = decode(&raw).expect_err("short media timestamp must fail");
            assert!(matches!(
                err,
                SessionError::Decode {
                    id: Some(msg_id::AV_MEDIA_WITH_TIMESTAMP_INDICATION),
                    ..
                }
            ));
        }
    }

    #[test]
    fn decode_rejects_empty_truncated_and_garbage_protobufs() {
        let required_proto_messages = vec![
            AvMessage::SetupRequest(wifi::AvChannelSetupRequest { config_index: 1 }),
            AvMessage::StartIndication(wifi::AvChannelStartIndication {
                session: 1,
                config: 0,
            }),
            AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
                media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
                max_unacked: 2,
                configs: vec![0],
            }),
            AvMessage::MediaAck(wifi::AvMediaAckIndication {
                session: 1,
                value: 1,
            }),
            AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
                disp_index: Some(0),
                focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
                focus_reason: wifi::video_focus_reason::Enum::None as i32,
            }),
            AvMessage::VideoFocusIndication(wifi::VideoFocusIndication {
                focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
                unrequested: false,
            }),
        ];

        for msg in required_proto_messages {
            let id = msg.id();
            let wire = encode(&msg);
            for cut in [2usize, 3, wire.len() - 1] {
                let truncated = wire.get(..cut).expect("valid prefix");
                let err = decode(truncated).expect_err("truncated AV protobuf must fail");
                assert!(
                    matches!(err, SessionError::Decode { id: Some(got), .. } if got == id),
                    "expected Decode for id 0x{id:04x} at cut {cut}, got {err:?}"
                );
            }
        }

        let all_proto_ids = [
            msg_id::SETUP_REQUEST,
            msg_id::START_INDICATION,
            msg_id::STOP_INDICATION,
            msg_id::SETUP_RESPONSE,
            msg_id::AV_MEDIA_ACK_INDICATION,
            msg_id::VIDEO_FOCUS_REQUEST,
            msg_id::VIDEO_FOCUS_INDICATION,
        ];
        let garbage_bodies: &[&[u8]] = &[
            &[0xFF, 0xFF, 0xFF, 0xFF, 0xFF],
            &[0x08],
            &[0x0A, 0x10, 0x01, 0x02],
            &[0x0E],
        ];

        for id in all_proto_ids {
            for body in garbage_bodies {
                let mut raw = Vec::with_capacity(2 + body.len());
                raw.extend_from_slice(&id.to_be_bytes());
                raw.extend_from_slice(body);
                let err = decode(&raw).expect_err("garbage AV protobuf must fail");
                assert!(
                    matches!(err, SessionError::Decode { id: Some(got), .. } if got == id),
                    "expected Decode for id 0x{id:04x}, got {err:?}"
                );
            }
        }
    }
}
