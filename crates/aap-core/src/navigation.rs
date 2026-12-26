//! Telling the head unit whether the phone or the car navigates.
//!
//! A phone claims navigation with a focus request on the control channel, and
//! says whether a route is running on the navigation channel, if the head unit
//! has one. A head unit may use either to decide what its driver display
//! shows. Claiming navigation may stop a route in the car's own maps.
//! While a route runs, the next turn goes out on the navigation channel too,
//! for a head unit that draws it itself.
//!
//! Pure encode/decode; [`crate::session`] decides when to send what.

use std::fmt;

use aap_proto::{navigation as turns, wifi};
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
    /// Phone -> head unit, on the navigation channel: the next turn.
    pub const TURN: u16 = 0x8006;
    /// Phone -> head unit, on the navigation channel: how far the next turn is.
    pub const TURN_DISTANCE: u16 = 0x8007;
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

/// The next turn of the phone's route.
#[derive(Clone, PartialEq, Eq, Default)]
pub struct Turn {
    /// What to do: a `TYPE_*` of the Android car app library's `Maneuver`,
    /// which uses the wire's numbers.
    pub maneuver: u32,
    /// Which exit to take, on a roundabout.
    pub exit_number: Option<u32>,
    /// How far to go around, on a roundabout, in degrees.
    pub exit_angle: Option<u32>,
    /// The road the turn leads to.
    pub road: String,
    /// The instruction in words.
    pub cue: String,
}

/// Leaves out the road and the instruction, which say where the driver is.
impl fmt::Debug for Turn {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Turn")
            .field("maneuver", &self.maneuver)
            .field("exit_number", &self.exit_number)
            .field("exit_angle", &self.exit_angle)
            .finish_non_exhaustive()
    }
}

/// How far away the next turn is.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct TurnDistance {
    /// The distance in metres.
    pub meters: u32,
    /// The number to show, rounded for the driver, without its unit.
    pub display_value: String,
    /// The unit of `display_value`: a `UNIT_*` of the Android car app
    /// library's `Distance`, which uses the wire's numbers.
    pub display_unit: u32,
    /// The time until the turn, if known.
    pub seconds: Option<u64>,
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

/// Encodes the next turn, or that there's none to show.
#[must_use]
pub fn turn(turn: Option<&Turn>) -> Bytes {
    let steps = turn
        .map(|turn| turns::NavigationStep {
            maneuver: Some(turns::NavigationManeuver {
                r#type: Some(turn.maneuver),
                roundabout_exit_number: turn.exit_number,
                roundabout_exit_angle: turn.exit_angle,
            }),
            road: Some(turns::NavigationRoad {
                name: Some(turn.road.clone()),
            }),
            cue: Some(turns::NavigationCue {
                alternate_text: vec![turn.cue.clone()],
            }),
        })
        .into_iter()
        .collect();
    encode(msg_id::TURN, &turns::NavigationState { steps })
}

/// Encodes how far the next turn is.
#[must_use]
pub fn turn_distance(distance: &TurnDistance) -> Bytes {
    encode(
        msg_id::TURN_DISTANCE,
        &turns::NavigationCurrentPosition {
            step_distance: Some(turns::NavigationStepDistance {
                distance: Some(turns::NavigationDistance {
                    meters: Some(distance.meters),
                    display_value: Some(distance.display_value.clone()),
                    display_unit: Some(distance.display_unit),
                }),
                time_to_step_seconds: distance.seconds,
            }),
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
    fn a_turn_has_the_layout_android_auto_sends() {
        let roundabout = Turn {
            maneuver: 34,
            exit_number: Some(2),
            exit_angle: None,
            road: "B St".to_owned(),
            cue: "Exit".to_owned(),
        };
        let mut expected = vec![0x80, 0x06, 0x0a, 22];
        expected.extend([0x0a, 4, 0x08, 34, 0x10, 2]);
        expected.extend([0x12, 6, 0x0a, 4]);
        expected.extend(b"B St");
        expected.extend([0x22, 6, 0x0a, 4]);
        expected.extend(b"Exit");
        assert_eq!(turn(Some(&roundabout)).as_ref(), expected);
        assert_eq!(turn(None).as_ref(), [0x80, 0x06]);
    }

    #[test]
    fn a_turn_distance_has_the_layout_android_auto_sends() {
        let distance = TurnDistance {
            meters: 100,
            display_value: "0.1".to_owned(),
            display_unit: 3,
            seconds: Some(9),
        };
        let mut expected = vec![0x80, 0x07, 0x0a, 13, 0x0a, 9, 0x08, 100, 0x12, 3];
        expected.extend(b"0.1");
        expected.extend([0x18, 3, 0x10, 9]);
        assert_eq!(turn_distance(&distance).as_ref(), expected);
    }

    #[test]
    fn a_logged_turn_does_not_say_where_it_is() {
        let turn = Turn {
            road: "Covell".to_owned(),
            cue: "Turn onto Covell".to_owned(),
            ..Turn::default()
        };
        assert!(!format!("{turn:?}").contains("Covell"));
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
