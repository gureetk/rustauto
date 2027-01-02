//! Control channel (channel 0) and common channel-open messages.
//!
//! Every AAP message payload starts with a big-endian `u16` message id.
//! `VERSION_REQUEST` and `VERSION_RESPONSE` carry raw big-endian `u16` fields,
//! `SSL_HANDSHAKE` carries raw TLS record bytes, and the remaining messages
//! carry `prost`-encoded protobufs from [`aap_proto::wifi`].
//!
//! Pure encode/decode only; protocol decisions live in [`crate::session`].

use aap_proto::wifi;
use bytes::{BufMut, Bytes, BytesMut};
use prost::Message as ProstMessage;

use crate::error::SessionError;

/// Logical channel id of the AAP control channel (channel 0).
pub const CONTROL_CHANNEL_ID: u8 = 0;

/// Wire status value indicating matching AAP protocol versions (`0x0000`).
pub const VERSION_STATUS_MATCH: u16 = 0x0000;

/// Wire status value indicating mismatched AAP protocol versions (`0xFFFF`).
pub const VERSION_STATUS_MISMATCH: u16 = 0xFFFF;

/// Wire message ids for AAP control and common channel-open messages.
pub mod msg_id {
    /// Head unit -> phone protocol version request (raw big-endian integers).
    pub const VERSION_REQUEST: u16 = 0x0001;
    /// Phone -> head unit protocol version response (raw big-endian integers).
    pub const VERSION_RESPONSE: u16 = 0x0002;
    /// Bidirectional TLS handshake record bytes (plaintext frame).
    pub const SSL_HANDSHAKE: u16 = 0x0003;
    /// Head unit -> phone authentication complete indication (protobuf).
    pub const AUTH_COMPLETE: u16 = 0x0004;
    /// Phone -> head unit service discovery request (protobuf).
    pub const SERVICE_DISCOVERY_REQUEST: u16 = 0x0005;
    /// Head unit -> phone service discovery response (protobuf).
    pub const SERVICE_DISCOVERY_RESPONSE: u16 = 0x0006;
    /// Phone -> head unit channel open request, sent on the target channel (protobuf).
    pub const CHANNEL_OPEN_REQUEST: u16 = 0x0007;
    /// Head unit -> phone channel open response, sent on the target channel (protobuf).
    pub const CHANNEL_OPEN_RESPONSE: u16 = 0x0008;
    /// Bidirectional keepalive ping request (protobuf).
    pub const PING_REQUEST: u16 = 0x000b;
    /// Bidirectional keepalive ping response echoing the timestamp (protobuf).
    pub const PING_RESPONSE: u16 = 0x000c;
    /// Bidirectional graceful shutdown request (protobuf).
    pub const SHUTDOWN_REQUEST: u16 = 0x000f;
    /// Bidirectional graceful shutdown response (protobuf).
    pub const SHUTDOWN_RESPONSE: u16 = 0x0010;
}

/// Version negotiation status in a [`ControlMessage::VersionResponse`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum VersionStatus {
    /// Protocol versions matched (`0x0000`).
    Match,
    /// Protocol versions did not match (`0xFFFF`).
    Mismatch,
    /// Any other raw 16-bit status code observed on the wire.
    Other(u16),
}

impl VersionStatus {
    /// Converts a raw big-endian wire status code into a [`VersionStatus`].
    #[must_use]
    pub const fn from_wire(raw: u16) -> Self {
        match raw {
            VERSION_STATUS_MATCH => Self::Match,
            VERSION_STATUS_MISMATCH => Self::Mismatch,
            other => Self::Other(other),
        }
    }

    /// Converts this status into its 16-bit wire value.
    #[must_use]
    pub const fn to_wire(self) -> u16 {
        match self {
            Self::Match => VERSION_STATUS_MATCH,
            Self::Mismatch => VERSION_STATUS_MISMATCH,
            Self::Other(raw) => raw,
        }
    }
}

/// Typed AAP control and common channel-open messages.
#[derive(Debug, Clone, PartialEq)]
pub enum ControlMessage {
    /// `VERSION_REQUEST` (`0x0001`): raw big-endian `(major, minor)`.
    VersionRequest {
        /// Requested major protocol version.
        major: u16,
        /// Requested minor protocol version.
        minor: u16,
    },
    /// `VERSION_RESPONSE` (`0x0002`): raw big-endian `(major, minor, status)`.
    VersionResponse {
        /// Selected major protocol version.
        major: u16,
        /// Selected minor protocol version.
        minor: u16,
        /// Match (`0x0000`) or mismatch (`0xFFFF`) status.
        status: VersionStatus,
    },
    /// `SSL_HANDSHAKE` (`0x0003`): raw TLS handshake bytes.
    SslHandshake(Bytes),
    /// `AUTH_COMPLETE` (`0x0004`).
    AuthComplete(wifi::AuthCompleteIndication),
    /// `SERVICE_DISCOVERY_REQUEST` (`0x0005`).
    ServiceDiscoveryRequest(wifi::ServiceDiscoveryRequest),
    /// `SERVICE_DISCOVERY_RESPONSE` (`0x0006`), boxed to keep the enum compact.
    ServiceDiscoveryResponse(Box<wifi::ServiceDiscoveryResponse>),
    /// `CHANNEL_OPEN_REQUEST` (`0x0007`).
    ChannelOpenRequest(wifi::ChannelOpenRequest),
    /// `CHANNEL_OPEN_RESPONSE` (`0x0008`).
    ChannelOpenResponse(wifi::ChannelOpenResponse),
    /// `PING_REQUEST` (`0x000b`).
    PingRequest(wifi::PingRequest),
    /// `PING_RESPONSE` (`0x000c`).
    PingResponse(wifi::PingResponse),
    /// `SHUTDOWN_REQUEST` (`0x000f`).
    ShutdownRequest(wifi::ShutdownRequest),
    /// `SHUTDOWN_RESPONSE` (`0x0010`).
    ShutdownResponse(wifi::ShutdownResponse),
    /// Any unrecognized 16-bit message id and its raw trailing payload.
    Unknown {
        /// Raw 16-bit big-endian message id.
        id: u16,
        /// Raw bytes following the 2-byte message id.
        payload: Bytes,
    },
}

impl ControlMessage {
    /// Returns the 16-bit wire message id for this message.
    #[must_use]
    pub const fn id(&self) -> u16 {
        match self {
            Self::VersionRequest { .. } => msg_id::VERSION_REQUEST,
            Self::VersionResponse { .. } => msg_id::VERSION_RESPONSE,
            Self::SslHandshake(_) => msg_id::SSL_HANDSHAKE,
            Self::AuthComplete(_) => msg_id::AUTH_COMPLETE,
            Self::ServiceDiscoveryRequest(_) => msg_id::SERVICE_DISCOVERY_REQUEST,
            Self::ServiceDiscoveryResponse(_) => msg_id::SERVICE_DISCOVERY_RESPONSE,
            Self::ChannelOpenRequest(_) => msg_id::CHANNEL_OPEN_REQUEST,
            Self::ChannelOpenResponse(_) => msg_id::CHANNEL_OPEN_RESPONSE,
            Self::PingRequest(_) => msg_id::PING_REQUEST,
            Self::PingResponse(_) => msg_id::PING_RESPONSE,
            Self::ShutdownRequest(_) => msg_id::SHUTDOWN_REQUEST,
            Self::ShutdownResponse(_) => msg_id::SHUTDOWN_RESPONSE,
            Self::Unknown { id, .. } => *id,
        }
    }

    /// Encodes this message into a wire payload starting with its big-endian
    /// `u16` message id.
    #[must_use]
    pub fn encode(&self) -> Bytes {
        encode(self)
    }

    /// Decodes a wire payload (starting with the big-endian `u16` message id)
    /// into a typed [`ControlMessage`].
    pub fn decode(bytes: &[u8]) -> Result<Self, SessionError> {
        decode(bytes)
    }
}

/// Encodes a [`ControlMessage`] into its plaintext wire payload (2-byte
/// big-endian message id followed by the message body).
#[must_use]
pub fn encode(msg: &ControlMessage) -> Bytes {
    match msg {
        ControlMessage::VersionRequest { major, minor } => {
            let mut buf = BytesMut::with_capacity(6);
            buf.put_u16(msg_id::VERSION_REQUEST);
            buf.put_u16(*major);
            buf.put_u16(*minor);
            buf.freeze()
        }
        ControlMessage::VersionResponse {
            major,
            minor,
            status,
        } => {
            let mut buf = BytesMut::with_capacity(8);
            buf.put_u16(msg_id::VERSION_RESPONSE);
            buf.put_u16(*major);
            buf.put_u16(*minor);
            buf.put_u16(status.to_wire());
            buf.freeze()
        }
        ControlMessage::SslHandshake(tls_bytes) => {
            let mut buf = BytesMut::with_capacity(2usize.saturating_add(tls_bytes.len()));
            buf.put_u16(msg_id::SSL_HANDSHAKE);
            buf.put_slice(tls_bytes);
            buf.freeze()
        }
        ControlMessage::AuthComplete(proto) => encode_proto(msg_id::AUTH_COMPLETE, proto),
        ControlMessage::ServiceDiscoveryRequest(proto) => {
            encode_proto(msg_id::SERVICE_DISCOVERY_REQUEST, proto)
        }
        ControlMessage::ServiceDiscoveryResponse(proto) => {
            encode_proto(msg_id::SERVICE_DISCOVERY_RESPONSE, proto.as_ref())
        }
        ControlMessage::ChannelOpenRequest(proto) => {
            encode_proto(msg_id::CHANNEL_OPEN_REQUEST, proto)
        }
        ControlMessage::ChannelOpenResponse(proto) => {
            encode_proto(msg_id::CHANNEL_OPEN_RESPONSE, proto)
        }
        ControlMessage::PingRequest(proto) => encode_proto(msg_id::PING_REQUEST, proto),
        ControlMessage::PingResponse(proto) => encode_proto(msg_id::PING_RESPONSE, proto),
        ControlMessage::ShutdownRequest(proto) => encode_proto(msg_id::SHUTDOWN_REQUEST, proto),
        ControlMessage::ShutdownResponse(proto) => encode_proto(msg_id::SHUTDOWN_RESPONSE, proto),
        ControlMessage::Unknown { id, payload } => {
            let mut buf = BytesMut::with_capacity(2usize.saturating_add(payload.len()));
            buf.put_u16(*id);
            buf.put_slice(payload);
            buf.freeze()
        }
    }
}

/// Decodes a plaintext AAP message payload (2-byte big-endian message id
/// followed by body bytes) into a typed [`ControlMessage`].
///
/// Total and panic-free: truncated headers, wrong-sized raw version payloads,
/// and malformed protobuf payloads return [`SessionError::Decode`]. Unknown
/// message ids are returned as [`ControlMessage::Unknown`] so the session layer
/// can log and ignore them.
pub fn decode(bytes: &[u8]) -> Result<ControlMessage, SessionError> {
    let [id_hi, id_lo, body @ ..] = bytes else {
        return Err(SessionError::Decode {
            id: None,
            detail: format!(
                "message shorter than 2-byte message id ({} bytes)",
                bytes.len()
            ),
        });
    };
    let id = u16::from_be_bytes([*id_hi, *id_lo]);

    match id {
        msg_id::VERSION_REQUEST => {
            let [maj_hi, maj_lo, min_hi, min_lo] = *body else {
                return Err(SessionError::Decode {
                    id: Some(id),
                    detail: format!(
                        "VERSION_REQUEST payload must be 4 bytes, got {}",
                        body.len()
                    ),
                });
            };
            Ok(ControlMessage::VersionRequest {
                major: u16::from_be_bytes([maj_hi, maj_lo]),
                minor: u16::from_be_bytes([min_hi, min_lo]),
            })
        }
        msg_id::VERSION_RESPONSE => {
            let [maj_hi, maj_lo, min_hi, min_lo, st_hi, st_lo] = *body else {
                return Err(SessionError::Decode {
                    id: Some(id),
                    detail: format!(
                        "VERSION_RESPONSE payload must be 6 bytes, got {}",
                        body.len()
                    ),
                });
            };
            Ok(ControlMessage::VersionResponse {
                major: u16::from_be_bytes([maj_hi, maj_lo]),
                minor: u16::from_be_bytes([min_hi, min_lo]),
                status: VersionStatus::from_wire(u16::from_be_bytes([st_hi, st_lo])),
            })
        }
        msg_id::SSL_HANDSHAKE => Ok(ControlMessage::SslHandshake(Bytes::copy_from_slice(body))),
        msg_id::AUTH_COMPLETE => Ok(ControlMessage::AuthComplete(decode_proto_non_empty(
            id, body,
        )?)),
        msg_id::SERVICE_DISCOVERY_REQUEST => Ok(ControlMessage::ServiceDiscoveryRequest(
            decode_proto_non_empty(id, body)?,
        )),
        msg_id::SERVICE_DISCOVERY_RESPONSE => Ok(ControlMessage::ServiceDiscoveryResponse(
            Box::new(decode_proto_non_empty(id, body)?),
        )),
        msg_id::CHANNEL_OPEN_REQUEST => Ok(ControlMessage::ChannelOpenRequest(
            decode_proto_non_empty(id, body)?,
        )),
        msg_id::CHANNEL_OPEN_RESPONSE => Ok(ControlMessage::ChannelOpenResponse(
            decode_proto_non_empty(id, body)?,
        )),
        msg_id::PING_REQUEST => Ok(ControlMessage::PingRequest(decode_proto_non_empty(
            id, body,
        )?)),
        msg_id::PING_RESPONSE => Ok(ControlMessage::PingResponse(decode_proto_non_empty(
            id, body,
        )?)),
        msg_id::SHUTDOWN_REQUEST => Ok(ControlMessage::ShutdownRequest(decode_proto_non_empty(
            id, body,
        )?)),
        msg_id::SHUTDOWN_RESPONSE => Ok(ControlMessage::ShutdownResponse(decode_proto(id, body)?)),
        other => Ok(ControlMessage::Unknown {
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
            detail: "empty protobuf payload for message with required fields".to_owned(),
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
    use crate::error::Error;

    fn sample_service_discovery_response() -> wifi::ServiceDiscoveryResponse {
        wifi::ServiceDiscoveryResponse {
            channels: vec![
                wifi::ChannelDescriptor {
                    channel_id: 1,
                    sensor_channel: Some(wifi::SensorChannel {
                        sensors: vec![wifi::Sensor {
                            r#type: wifi::sensor_type::Enum::DrivingStatus as i32,
                        }],
                    }),
                    av_channel: None,
                    input_channel: None,
                    av_input_channel: None,
                    bluetooth_channel: None,
                    navigation_channel: None,
                    media_info_channel: None,
                    vendor_extension_channel: None,
                    wifi_channel: None,
                },
                wifi::ChannelDescriptor {
                    channel_id: 3,
                    sensor_channel: None,
                    av_channel: Some(wifi::AvChannel {
                        stream_type: wifi::av_stream_type::Enum::Video as i32,
                        audio_type: None,
                        audio_configs: Vec::new(),
                        video_configs: vec![wifi::VideoConfig {
                            video_resolution: wifi::video_resolution::Enum::_720p as i32,
                            video_fps: wifi::video_fps::Enum::_30 as i32,
                            margin_width: 256,
                            margin_height: 120,
                            dpi: 160,
                            additional_depth: Some(0),
                            video_codec_type: None,
                            ui_config: None,
                        }],
                        available_while_in_call: Some(true),
                        display_type: None,
                    }),
                    input_channel: None,
                    av_input_channel: None,
                    bluetooth_channel: None,
                    navigation_channel: None,
                    media_info_channel: None,
                    vendor_extension_channel: None,
                    wifi_channel: None,
                },
            ],
            head_unit_name: "Desk HU".to_owned(),
            car_model: "Test Car".to_owned(),
            car_year: "2025".to_owned(),
            car_serial: "SN-0001".to_owned(),
            left_hand_drive_vehicle: true,
            headunit_manufacturer: "RustAuto".to_owned(),
            headunit_model: "DHU".to_owned(),
            sw_build: "build-1".to_owned(),
            sw_version: "1.0".to_owned(),
            can_play_native_media_during_vr: false,
            hide_clock: Some(true),
        }
    }

    #[test]
    fn round_trip_version_request_and_wire_layout() {
        let msg = ControlMessage::VersionRequest { major: 1, minor: 7 };
        let wire = encode(&msg);
        assert_eq!(&wire[..], &[0x00, 0x01, 0x00, 0x01, 0x00, 0x07]);
        assert_eq!(msg.id(), msg_id::VERSION_REQUEST);
        assert_eq!(decode(&wire).expect("decodes"), msg);
    }

    #[test]
    fn round_trip_version_response_statuses_and_wire_layout() {
        let matched = ControlMessage::VersionResponse {
            major: 1,
            minor: 6,
            status: VersionStatus::Match,
        };
        let wire = encode(&matched);
        assert_eq!(&wire[..], &[0x00, 0x02, 0x00, 0x01, 0x00, 0x06, 0x00, 0x00]);
        assert_eq!(decode(&wire).expect("decodes"), matched);

        let mismatched = ControlMessage::VersionResponse {
            major: 1,
            minor: 0,
            status: VersionStatus::Mismatch,
        };
        let wire = encode(&mismatched);
        assert_eq!(&wire[..], &[0x00, 0x02, 0x00, 0x01, 0x00, 0x00, 0xFF, 0xFF]);
        assert_eq!(decode(&wire).expect("decodes"), mismatched);

        let other = ControlMessage::VersionResponse {
            major: 2,
            minor: 3,
            status: VersionStatus::Other(0x1234),
        };
        let wire = encode(&other);
        assert_eq!(decode(&wire).expect("decodes"), other);
    }

    #[test]
    fn round_trip_all_control_messages() {
        let cases = vec![
            ControlMessage::VersionRequest { major: 1, minor: 5 },
            ControlMessage::VersionResponse {
                major: 1,
                minor: 5,
                status: VersionStatus::Match,
            },
            ControlMessage::SslHandshake(Bytes::new()),
            ControlMessage::SslHandshake(Bytes::from_static(&[0x16, 0x03, 0x03, 0x00, 0x02, 1, 2])),
            ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                status: wifi::AuthCompleteIndicationStatus::Ok as i32,
            }),
            ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                status: wifi::AuthCompleteIndicationStatus::Fail as i32,
            }),
            ControlMessage::ServiceDiscoveryRequest(wifi::ServiceDiscoveryRequest {
                device_name: "Pixel".to_owned(),
                device_brand: "Google".to_owned(),
            }),
            ControlMessage::ServiceDiscoveryResponse(Box::new(sample_service_discovery_response())),
            ControlMessage::ChannelOpenRequest(wifi::ChannelOpenRequest {
                priority: 0,
                channel_id: 3,
            }),
            ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                status: wifi::status::Enum::Ok as i32,
            }),
            ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                status: wifi::status::Enum::Fail as i32,
            }),
            ControlMessage::PingRequest(wifi::PingRequest {
                timestamp: 123_456_789,
            }),
            ControlMessage::PingResponse(wifi::PingResponse { timestamp: -42 }),
            ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
                reason: wifi::shutdown_reason::Enum::Quit as i32,
            }),
            ControlMessage::ShutdownResponse(wifi::ShutdownResponse {}),
            ControlMessage::Unknown {
                id: 0x0099,
                payload: Bytes::from_static(&[0xDE, 0xAD, 0xBE, 0xEF]),
            },
            ControlMessage::Unknown {
                id: 0xFFFF,
                payload: Bytes::new(),
            },
        ];

        for msg in cases {
            let wire = msg.encode();
            let decoded = ControlMessage::decode(&wire).expect("valid message decodes");
            assert_eq!(decoded.id(), msg.id());
            assert_eq!(decoded, msg);
        }
    }

    #[test]
    fn decode_rejects_short_header() {
        for input in [&[][..], &[0x00][..]] {
            let err = decode(input).expect_err("must reject <2 bytes");
            assert!(matches!(err, SessionError::Decode { id: None, .. }));
            let top: Error = err.into();
            assert!(matches!(top, Error::Session(SessionError::Decode { .. })));
        }
    }

    #[test]
    fn decode_rejects_wrong_length_version_messages() {
        for bad_len in [0usize, 1, 2, 3, 5, 8] {
            let mut raw = vec![0x00, 0x01];
            raw.resize(2 + bad_len, 0xAA);
            let err = decode(&raw).expect_err("invalid VERSION_REQUEST len must fail");
            assert!(matches!(
                err,
                SessionError::Decode {
                    id: Some(msg_id::VERSION_REQUEST),
                    ..
                }
            ));
        }

        for bad_len in [0usize, 1, 2, 3, 4, 5, 7, 10] {
            let mut raw = vec![0x00, 0x02];
            raw.resize(2 + bad_len, 0xBB);
            let err = decode(&raw).expect_err("invalid VERSION_RESPONSE len must fail");
            assert!(matches!(
                err,
                SessionError::Decode {
                    id: Some(msg_id::VERSION_RESPONSE),
                    ..
                }
            ));
        }
    }

    #[test]
    fn decode_rejects_truncated_and_garbage_protobufs() {
        let proto_messages = vec![
            ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                status: wifi::AuthCompleteIndicationStatus::Ok as i32,
            }),
            ControlMessage::ServiceDiscoveryRequest(wifi::ServiceDiscoveryRequest {
                device_name: "rustauto".to_owned(),
                device_brand: "rustauto".to_owned(),
            }),
            ControlMessage::ServiceDiscoveryResponse(Box::new(sample_service_discovery_response())),
            ControlMessage::ChannelOpenRequest(wifi::ChannelOpenRequest {
                priority: 0,
                channel_id: 2,
            }),
            ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                status: wifi::status::Enum::Ok as i32,
            }),
            ControlMessage::PingRequest(wifi::PingRequest { timestamp: 999_999 }),
            ControlMessage::PingResponse(wifi::PingResponse { timestamp: 999_999 }),
            ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
                reason: wifi::shutdown_reason::Enum::Quit as i32,
            }),
        ];

        for msg in proto_messages {
            let id = msg.id();
            let wire = encode(&msg);
            // Empty body (just the 2-byte id), cut right after the first tag (3 bytes),
            // and cut 1 byte before the end (mid-field truncation) must all fail.
            for cut in [2usize, 3, wire.len() - 1] {
                let truncated = wire.get(..cut).expect("valid prefix");
                let err = decode(truncated).expect_err("truncated protobuf must fail");
                assert!(
                    matches!(err, SessionError::Decode { id: Some(got), .. } if got == id),
                    "expected Decode for id 0x{id:04x} at cut {cut}, got {err:?}"
                );
            }
        }

        // Malformed protobuf wire bytes for every protobuf id (including ShutdownResponse).
        let all_proto_ids = [
            msg_id::AUTH_COMPLETE,
            msg_id::SERVICE_DISCOVERY_REQUEST,
            msg_id::SERVICE_DISCOVERY_RESPONSE,
            msg_id::CHANNEL_OPEN_REQUEST,
            msg_id::CHANNEL_OPEN_RESPONSE,
            msg_id::PING_REQUEST,
            msg_id::PING_RESPONSE,
            msg_id::SHUTDOWN_REQUEST,
            msg_id::SHUTDOWN_RESPONSE,
        ];
        let garbage_bodies: &[&[u8]] = &[
            &[0xFF, 0xFF, 0xFF, 0xFF, 0xFF],
            &[0x08],                   // truncated varint
            &[0x0A, 0x10, 0x01, 0x02], // truncated length-delimited field
            &[0x0E],                   // invalid wire type 6
        ];

        for id in all_proto_ids {
            for body in garbage_bodies {
                let mut raw = Vec::with_capacity(2 + body.len());
                raw.extend_from_slice(&id.to_be_bytes());
                raw.extend_from_slice(body);
                let err = decode(&raw).expect_err("garbage protobuf must fail");
                assert!(
                    matches!(err, SessionError::Decode { id: Some(got), .. } if got == id),
                    "expected Decode for id 0x{id:04x}, got {err:?}"
                );
            }
        }
    }
}
