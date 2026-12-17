//! Sensor channel messages: data the car reports about itself.
//!
//! Every sensor channel-specific payload starts with a big-endian `u16`
//! message id from `Wifi.proto`'s `SensorChannelMessage.Enum`, followed by a
//! `prost`-encoded protobuf:
//! - `0x8001` (`SENSOR_START_REQUEST`, phone -> head unit): start reporting
//!   one sensor (`SensorStartRequestMessage`).
//! - `0x8002` (`SENSOR_START_RESPONSE`, head unit -> phone):
//!   `SensorStartResponseMessage`.
//! - `0x8003` (`SENSOR_EVENT_INDICATION`, head unit -> phone): sensor readings
//!   (`SensorEventIndication`).
//!
//! rustauto only asks for night mode (`NIGHT_DATA`), which the head unit
//! reports from its light sensor or headlights, so the car screen can switch
//! between its day and night themes with the car.
//!
//! Pure encode/decode; decoding is total and never panics.

use aap_proto::wifi;
use bytes::{BufMut, Bytes, BytesMut};
use prost::Message as ProstMessage;

use crate::error::SessionError;

/// Wire message ids for sensor channel-specific messages (`SensorChannelMessage.Enum`).
pub mod msg_id {
    /// Phone -> head unit request to start reporting a sensor.
    pub const SENSOR_START_REQUEST: u16 = 0x8001;
    /// Head unit -> phone answer to a start request.
    pub const SENSOR_START_RESPONSE: u16 = 0x8002;
    /// Head unit -> phone sensor readings.
    pub const SENSOR_EVENT_INDICATION: u16 = 0x8003;
}

/// A sensor a head unit can advertise on its sensor channel
/// (`SensorType.Enum`). Only the ones rustauto uses or logs are named.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum SensorKind {
    /// Day or night, from the car's light sensor or headlights (`NIGHT_DATA`).
    Night,
    /// Whether the car is moving and what the driver may do (`DRIVING_STATUS`).
    DrivingStatus,
    /// GPS location (`LOCATION`).
    Location,
    /// Car speed (`CAR_SPEED`).
    Speed,
    /// Any other wire value.
    Other(i32),
}

impl SensorKind {
    /// Parses a raw `SensorType.Enum` wire integer.
    #[must_use]
    pub const fn from_wire(raw: i32) -> Self {
        match raw {
            10 => Self::Night,
            13 => Self::DrivingStatus,
            1 => Self::Location,
            3 => Self::Speed,
            other => Self::Other(other),
        }
    }

    /// The `SensorType.Enum` wire value.
    #[must_use]
    pub const fn to_wire(self) -> i32 {
        match self {
            Self::Night => 10,
            Self::DrivingStatus => 13,
            Self::Location => 1,
            Self::Speed => 3,
            Self::Other(raw) => raw,
        }
    }
}

/// A decoded sensor channel message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SensorMessage {
    /// The head unit's answer to [`start_request`]: its raw `Status.Enum`.
    StartResponse {
        /// `0` is OK.
        status: i32,
    },
    /// Sensor readings. Only night mode is decoded.
    Event {
        /// The last night mode reading in the message, if it had one.
        night: Option<bool>,
    },
    /// A sensor message rustauto doesn't handle.
    Unknown {
        /// Big-endian message id.
        id: u16,
    },
}

/// The `SENSOR_START_REQUEST` payload for `kind`. A refresh interval of 0
/// asks for a reading whenever the value changes.
#[must_use]
pub fn start_request(kind: SensorKind) -> Bytes {
    let proto = wifi::SensorStartRequestMessage {
        sensor_type: kind.to_wire(),
        refresh_interval: 0,
    };
    let mut buf = BytesMut::with_capacity(2usize.saturating_add(proto.encoded_len()));
    buf.put_u16(msg_id::SENSOR_START_REQUEST);
    proto.encode_raw(&mut buf);
    buf.freeze()
}

/// Decodes a sensor channel payload. Malformed messages return
/// [`SessionError::Decode`] and never panic.
pub fn decode(bytes: &[u8]) -> Result<SensorMessage, SessionError> {
    let [hi, lo, body @ ..] = bytes else {
        return Err(SessionError::Decode {
            id: None,
            detail: format!(
                "sensor message shorter than 2-byte message id ({} bytes)",
                bytes.len()
            ),
        });
    };
    let id = u16::from_be_bytes([*hi, *lo]);
    match id {
        msg_id::SENSOR_START_RESPONSE => {
            let resp: wifi::SensorStartResponseMessage = decode_proto(id, body)?;
            Ok(SensorMessage::StartResponse {
                status: resp.status,
            })
        }
        msg_id::SENSOR_EVENT_INDICATION => {
            let ind: wifi::SensorEventIndication = decode_proto(id, body)?;
            Ok(SensorMessage::Event {
                night: ind.night_mode.last().map(|n| n.is_night),
            })
        }
        other => Ok(SensorMessage::Unknown { id: other }),
    }
}

fn decode_proto<T: ProstMessage + Default>(id: u16, body: &[u8]) -> Result<T, SessionError> {
    T::decode(body).map_err(|err| SessionError::Decode {
        id: Some(id),
        detail: err.to_string(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn with_id(id: u16, proto: &impl ProstMessage) -> Vec<u8> {
        let mut bytes = id.to_be_bytes().to_vec();
        bytes.extend(proto.encode_to_vec());
        bytes
    }

    fn night_event(readings: &[bool]) -> Vec<u8> {
        with_id(
            msg_id::SENSOR_EVENT_INDICATION,
            &wifi::SensorEventIndication {
                night_mode: readings
                    .iter()
                    .map(|&is_night| wifi::NightMode { is_night })
                    .collect(),
                ..Default::default()
            },
        )
    }

    #[test]
    fn start_request_asks_for_night_on_change() {
        let bytes = start_request(SensorKind::Night);
        assert_eq!(bytes.get(..2), Some(&[0x80, 0x01][..]));
        let req = wifi::SensorStartRequestMessage::decode(bytes.get(2..).unwrap_or_default())
            .expect("decodes");
        assert_eq!(req.sensor_type, wifi::sensor_type::Enum::NightData as i32);
        assert_eq!(req.refresh_interval, 0);
    }

    #[test]
    fn sensor_kinds_round_trip_and_keep_unknown_values() {
        for raw in [1, 3, 10, 13, 0, 21, 99, -1] {
            assert_eq!(SensorKind::from_wire(raw).to_wire(), raw);
        }
        assert_eq!(
            SensorKind::from_wire(wifi::sensor_type::Enum::NightData as i32),
            SensorKind::Night
        );
        assert_eq!(SensorKind::from_wire(21), SensorKind::Other(21));
    }

    #[test]
    fn decodes_night_readings_keeping_the_last_one() {
        assert_eq!(
            decode(&night_event(&[true])).expect("decodes"),
            SensorMessage::Event { night: Some(true) }
        );
        assert_eq!(
            decode(&night_event(&[true, false])).expect("decodes"),
            SensorMessage::Event { night: Some(false) }
        );
    }

    #[test]
    fn events_without_night_mode_carry_none() {
        let speed_only = with_id(
            msg_id::SENSOR_EVENT_INDICATION,
            &wifi::SensorEventIndication {
                speed: vec![wifi::Speed {
                    speed: 1000,
                    cruise_engaged: None,
                    cruise_set_speed: None,
                }],
                ..Default::default()
            },
        );
        assert_eq!(
            decode(&speed_only).expect("decodes"),
            SensorMessage::Event { night: None }
        );
        assert_eq!(
            decode(&[0x80, 0x03]).expect("decodes"),
            SensorMessage::Event { night: None }
        );
    }

    #[test]
    fn decodes_start_responses_and_unknown_ids() {
        let ok = with_id(
            msg_id::SENSOR_START_RESPONSE,
            &wifi::SensorStartResponseMessage { status: 0 },
        );
        assert_eq!(
            decode(&ok).expect("decodes"),
            SensorMessage::StartResponse { status: 0 }
        );
        assert_eq!(
            decode(&[0x80, 0x07, 0x01]).expect("decodes"),
            SensorMessage::Unknown { id: 0x8007 }
        );
    }

    #[test]
    fn rejects_short_and_garbage_payloads_without_panicking() {
        assert!(decode(&[]).is_err());
        assert!(decode(&[0x80]).is_err());
        assert!(decode(&[0x80, 0x03, 0xff, 0xff, 0xff]).is_err());
        assert!(decode(&[0x80, 0x02, 0x08]).is_err());
        // A night reading cut off before its value.
        assert!(decode(&[0x80, 0x03, 0x52, 0x02, 0x08]).is_err());
    }
}
