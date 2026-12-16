//! Input channel messages: the head unit's touch screen and buttons.
//!
//! Every input channel-specific payload starts with a big-endian `u16` message
//! id from `Wifi.proto`'s `InputChannelMessage.Enum`, followed by a
//! `prost`-encoded protobuf:
//! - `0x8001` (`INPUT_EVENT_INDICATION`, head unit -> phone): touches and
//!   button presses (`InputEventIndication`).
//! - `0x8002` (`BINDING_REQUEST`, phone -> head unit): the hardware key codes
//!   the phone wants sent to it (`BindingRequest`).
//! - `0x8003` (`BINDING_RESPONSE`, head unit -> phone): `BindingResponse`.
//!
//! rustauto binds no keys yet, so the head unit keeps handling its own
//! buttons (steering wheel media keys keep working over Bluetooth). Touches
//! arrive regardless of key bindings.
//!
//! Pure encode/decode; decoding is total and never panics.

use aap_proto::wifi;
use bytes::{BufMut, Bytes, BytesMut};
use prost::Message as ProstMessage;

use crate::error::SessionError;

/// Wire message ids for input channel-specific messages (`InputChannelMessage.Enum`).
pub mod msg_id {
    /// Head unit -> phone touch and button events (`InputEventIndication`).
    pub const INPUT_EVENT_INDICATION: u16 = 0x8001;
    /// Phone -> head unit key binding request (`BindingRequest`).
    pub const BINDING_REQUEST: u16 = 0x8002;
    /// Head unit -> phone key binding answer (`BindingResponse`).
    pub const BINDING_RESPONSE: u16 = 0x8003;
}

/// What a touch event did, as in Android's `MotionEvent` actions.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum TouchAction {
    /// First finger down (`ACTION_DOWN`).
    Press,
    /// Last finger up (`ACTION_UP`).
    Release,
    /// One or more fingers moved (`ACTION_MOVE`).
    Drag,
    /// Another finger down (`ACTION_POINTER_DOWN`); see [`TouchInput::action_index`].
    PointerDown,
    /// A finger other than the last one up (`ACTION_POINTER_UP`).
    PointerUp,
    /// A wire value rustauto doesn't know.
    Unknown(i32),
}

impl TouchAction {
    /// Parses a raw `TouchAction.Enum` wire integer.
    #[must_use]
    pub const fn from_wire(raw: i32) -> Self {
        match raw {
            0 => Self::Press,
            1 => Self::Release,
            2 => Self::Drag,
            5 => Self::PointerDown,
            6 => Self::PointerUp,
            other => Self::Unknown(other),
        }
    }

    /// The wire value, which matches Android's `MotionEvent` action constants.
    #[must_use]
    pub const fn to_wire(self) -> i32 {
        match self {
            Self::Press => 0,
            Self::Release => 1,
            Self::Drag => 2,
            Self::PointerDown => 5,
            Self::PointerUp => 6,
            Self::Unknown(raw) => raw,
        }
    }
}

/// One finger on the head unit's touch screen.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct TouchPointer {
    /// Stable id of the finger while it stays down.
    pub id: u32,
    /// X in the touch screen's coordinates (see [`crate::session::TouchScreenSize`]).
    pub x: u32,
    /// Y in the touch screen's coordinates.
    pub y: u32,
}

/// A touch screen event from the head unit.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TouchInput {
    /// Head unit timestamp (its own clock; microseconds on the DHU).
    pub timestamp: u64,
    /// What happened.
    pub action: TouchAction,
    /// For [`TouchAction::PointerDown`] and [`TouchAction::PointerUp`]: the
    /// index into [`Self::pointers`] of the finger that went down or up.
    pub action_index: u32,
    /// Every finger currently on the screen.
    pub pointers: Vec<TouchPointer>,
}

/// A decoded input channel message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InputMessage {
    /// A touch screen event.
    Touch(TouchInput),
    /// Button or knob events, which rustauto doesn't use yet. Counts only.
    Buttons {
        /// Number of key events in the message.
        keys: usize,
    },
    /// The head unit's answer to [`binding_request`]: its raw `Status.Enum`.
    BindingResponse {
        /// `0` is OK.
        status: i32,
    },
    /// An input message rustauto doesn't handle.
    Unknown {
        /// Big-endian message id.
        id: u16,
    },
}

/// The `BINDING_REQUEST` payload binding no keys: touches only.
#[must_use]
pub fn binding_request() -> Bytes {
    encode_proto(
        msg_id::BINDING_REQUEST,
        &wifi::BindingRequest {
            scan_codes: Vec::new(),
        },
    )
}

/// Decodes an input channel payload. Malformed messages return
/// [`SessionError::Decode`] and never panic.
pub fn decode(bytes: &[u8]) -> Result<InputMessage, SessionError> {
    let [hi, lo, body @ ..] = bytes else {
        return Err(SessionError::Decode {
            id: None,
            detail: format!(
                "input message shorter than 2-byte message id ({} bytes)",
                bytes.len()
            ),
        });
    };
    let id = u16::from_be_bytes([*hi, *lo]);
    match id {
        msg_id::INPUT_EVENT_INDICATION => {
            let ind: wifi::InputEventIndication = decode_proto(id, body)?;
            if let Some(touch) = ind.touch_event {
                return Ok(InputMessage::Touch(TouchInput {
                    timestamp: ind.timestamp,
                    action: TouchAction::from_wire(touch.touch_action),
                    action_index: touch.action_index.unwrap_or(0),
                    pointers: touch
                        .touch_location
                        .iter()
                        .map(|loc| TouchPointer {
                            id: loc.pointer_id,
                            x: loc.x,
                            y: loc.y,
                        })
                        .collect(),
                }));
            }
            let keys = ind
                .button_event
                .as_ref()
                .map_or(0, |b| b.button_events.len());
            Ok(InputMessage::Buttons { keys })
        }
        msg_id::BINDING_RESPONSE => {
            let resp: wifi::BindingResponse = decode_proto(id, body)?;
            Ok(InputMessage::BindingResponse {
                status: resp.status,
            })
        }
        other => Ok(InputMessage::Unknown { id: other }),
    }
}

fn encode_proto<T: ProstMessage>(id: u16, proto: &T) -> Bytes {
    let mut buf = BytesMut::with_capacity(2usize.saturating_add(proto.encoded_len()));
    buf.put_u16(id);
    proto.encode_raw(&mut buf);
    buf.freeze()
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

    fn indication(touch: Option<wifi::TouchEvent>, buttons: usize) -> Bytes {
        let button_event = (buttons > 0).then(|| wifi::ButtonEvents {
            button_events: (0..buttons)
                .map(|i| wifi::ButtonEvent {
                    scan_code: u32::try_from(i).unwrap_or(0),
                    is_pressed: true,
                    meta: None,
                    long_press: None,
                })
                .collect(),
        });
        encode_proto(
            msg_id::INPUT_EVENT_INDICATION,
            &wifi::InputEventIndication {
                timestamp: 1234,
                disp_channel: None,
                touch_event: touch,
                button_event,
                absolute_input_event: None,
                relative_input_event: None,
            },
        )
    }

    #[test]
    fn binding_request_binds_no_keys() {
        let bytes = binding_request();
        assert_eq!(&bytes[..2], &[0x80, 0x02]);
        let req = wifi::BindingRequest::decode(&bytes[2..]).expect("decodes");
        assert!(req.scan_codes.is_empty());
    }

    #[test]
    fn decodes_a_two_finger_touch() {
        let bytes = indication(
            Some(wifi::TouchEvent {
                touch_location: vec![
                    wifi::TouchLocation {
                        x: 10,
                        y: 20,
                        pointer_id: 0,
                    },
                    wifi::TouchLocation {
                        x: 700,
                        y: 400,
                        pointer_id: 1,
                    },
                ],
                action_index: Some(1),
                touch_action: 5,
            }),
            0,
        );
        let InputMessage::Touch(touch) = decode(&bytes).expect("decodes") else {
            panic!("expected a touch");
        };
        assert_eq!(touch.timestamp, 1234);
        assert_eq!(touch.action, TouchAction::PointerDown);
        assert_eq!(touch.action_index, 1);
        assert_eq!(
            touch.pointers,
            vec![
                TouchPointer {
                    id: 0,
                    x: 10,
                    y: 20
                },
                TouchPointer {
                    id: 1,
                    x: 700,
                    y: 400
                },
            ]
        );
    }

    #[test]
    fn touch_actions_round_trip_and_keep_unknown_values() {
        for raw in [0, 1, 2, 5, 6, 3, 42, -1] {
            assert_eq!(TouchAction::from_wire(raw).to_wire(), raw);
        }
        assert_eq!(TouchAction::from_wire(3), TouchAction::Unknown(3));
    }

    #[test]
    fn button_events_are_counted_not_decoded() {
        let bytes = indication(None, 2);
        assert_eq!(
            decode(&bytes).expect("decodes"),
            InputMessage::Buttons { keys: 2 }
        );
    }

    #[test]
    fn decodes_binding_response_and_unknown_ids() {
        let bytes = encode_proto(
            msg_id::BINDING_RESPONSE,
            &wifi::BindingResponse { status: 0 },
        );
        assert_eq!(
            decode(&bytes).expect("decodes"),
            InputMessage::BindingResponse { status: 0 }
        );
        assert_eq!(
            decode(&[0x80, 0x09, 0x01]).expect("decodes"),
            InputMessage::Unknown { id: 0x8009 }
        );
    }

    #[test]
    fn rejects_short_and_garbage_payloads_without_panicking() {
        assert!(decode(&[]).is_err());
        assert!(decode(&[0x80]).is_err());
        // prost fills missing proto2 required fields with defaults, so an
        // empty indication is an event with nothing in it.
        assert_eq!(
            decode(&[0x80, 0x01]).expect("decodes"),
            InputMessage::Buttons { keys: 0 }
        );
        assert!(decode(&[0x80, 0x01, 0xff, 0xff, 0xff]).is_err());
        assert!(decode(&[0x80, 0x03, 0x08]).is_err());
    }
}
