//! Telling the head unit whether the phone or the car navigates.
//!
//! A phone claims navigation with a focus request on the control channel, and
//! says whether a route is running on the navigation channel, if the head unit
//! has one. A head unit may use either to decide what its driver display
//! shows. Claiming navigation may stop a route in the car's own maps.
//!
//! Pure encode/decode; [`crate::session`] decides when to send what.

use aap_proto::wifi;
use bytes::{BufMut, Bytes, BytesMut};
use prost::Message as ProstMessage;

use crate::error::SessionError;

/// Wire message ids for navigation.
pub mod msg_id {
    /// Phone -> head unit, on the control channel: who should navigate.
    pub const FOCUS_REQUEST: u16 = 0x000d;
    /// Head unit -> phone, on the control channel: who navigates now.
    pub const FOCUS_RESPONSE: u16 = 0x000e;
    /// Phone -> head unit, on the navigation channel: whether a route is running.
    pub const STATUS: u16 = 0x8003;
}

/// What the phone tells the head unit about its navigation.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub enum NavigationClaim {
    /// Navigation is left to the car.
    #[default]
    None,
    /// The phone navigates, but has no route.
    Focus,
    /// The phone navigates and a route is running.
    Route,
}

/// Who navigates: `NavFocusType` on the wire.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum NavigationFocus {
    /// The car's own maps (1).
    Car,
    /// The phone (2).
    Phone,
    /// Any other value.
    Unknown(u32),
}

impl NavigationFocus {
    const fn from_wire(raw: u32) -> Self {
        match raw {
            1 => Self::Car,
            2 => Self::Phone,
            other => Self::Unknown(other),
        }
    }

    const fn to_wire(self) -> u32 {
        match self {
            Self::Car => 1,
            Self::Phone => 2,
            Self::Unknown(raw) => raw,
        }
    }
}

/// Encodes the request that `focus` should navigate.
#[must_use]
pub fn focus_request(focus: NavigationFocus) -> Bytes {
    encode(
        msg_id::FOCUS_REQUEST,
        &wifi::NavigationFocusRequest {
            r#type: focus.to_wire(),
        },
    )
}

/// Encodes whether a route is running.
#[must_use]
pub fn status(route: bool) -> Bytes {
    let status = if route {
        wifi::navigation_status::Enum::Active
    } else {
        wifi::navigation_status::Enum::Inactive
    };
    encode(
        msg_id::STATUS,
        &wifi::NavigationStatus {
            status: status as i32,
        },
    )
}

/// Reads who navigates from a control message, or `None` if it's another
/// message.
pub fn decode_focus_response(payload: &[u8]) -> Result<Option<NavigationFocus>, SessionError> {
    let Some((id, body)) = payload.split_first_chunk::<2>() else {
        return Ok(None);
    };
    if u16::from_be_bytes(*id) != msg_id::FOCUS_RESPONSE {
        return Ok(None);
    }
    let response =
        wifi::NavigationFocusResponse::decode(body).map_err(|err| SessionError::Decode {
            id: Some(msg_id::FOCUS_RESPONSE),
            detail: err.to_string(),
        })?;
    Ok(Some(NavigationFocus::from_wire(response.r#type)))
}

fn encode(id: u16, message: &impl ProstMessage) -> Bytes {
    let mut buf = BytesMut::with_capacity(message.encoded_len().saturating_add(2));
    buf.put_u16(id);
    buf.put_slice(&message.encode_to_vec());
    buf.freeze()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn requests_have_the_bytes_android_auto_sends() {
        assert_eq!(
            focus_request(NavigationFocus::Phone).as_ref(),
            [0x00, 0x0d, 0x08, 2]
        );
        assert_eq!(
            focus_request(NavigationFocus::Car).as_ref(),
            [0x00, 0x0d, 0x08, 1]
        );
        assert_eq!(status(true).as_ref(), [0x80, 0x03, 0x08, 1]);
        assert_eq!(status(false).as_ref(), [0x80, 0x03, 0x08, 2]);
    }

    #[test]
    fn only_a_focus_response_is_read() {
        let read = |payload: &[u8]| decode_focus_response(payload).expect("a valid message");
        assert_eq!(read(&[0x00, 0x0e, 0x08, 2]), Some(NavigationFocus::Phone));
        assert_eq!(read(&[0x00, 0x0e, 0x08, 1]), Some(NavigationFocus::Car));
        assert_eq!(
            read(&[0x00, 0x0e, 0x08, 9]),
            Some(NavigationFocus::Unknown(9))
        );
        assert_eq!(read(&[0x00, 0x0b, 0x08, 2]), None);
        assert_eq!(read(&[0x00]), None);
        assert!(decode_focus_response(&[0x00, 0x0e, 0x08]).is_err());
    }
}
