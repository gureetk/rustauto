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
//! The head unit lists its hardware keys (Android `KeyEvent` key codes) in the
//! input channel's `supported_keycodes`. The phone binds the ones it wants
//! ([`binding_request`]); the head unit then sends their presses here instead
//! of handling them itself. Unbound keys stay with the car (steering wheel
//! media keys keep working over Bluetooth). Touches arrive regardless of key
//! bindings.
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

/// Android `KeyEvent` key codes a head unit sends for its hardware keys.
pub mod keycode {
    /// Call: answer, or open the phone.
    pub const CALL: u32 = 5;
    /// End call.
    pub const ENDCALL: u32 = 6;
    /// A headset's single button: play/pause, or answer and hang up.
    pub const HEADSETHOOK: u32 = 79;
    /// Search, which head units send for their voice button.
    pub const SEARCH: u32 = 84;
    /// Media play/pause.
    pub const MEDIA_PLAY_PAUSE: u32 = 85;
    /// Media stop.
    pub const MEDIA_STOP: u32 = 86;
    /// Media next track.
    pub const MEDIA_NEXT: u32 = 87;
    /// Media previous track.
    pub const MEDIA_PREVIOUS: u32 = 88;
    /// Media play.
    pub const MEDIA_PLAY: u32 = 126;
    /// Media pause.
    pub const MEDIA_PAUSE: u32 = 127;
    /// Voice assistant.
    pub const VOICE_ASSIST: u32 = 231;
}

/// The steering wheel keys rustauto handles: media and call. Not the voice
/// key ([`keycode::SEARCH`] or [`keycode::VOICE_ASSIST`]), which stays with
/// the car: Android doesn't let rustauto open the phone's assistant from the
/// background. Nor the rotary knob or the D-pad, which need something to move
/// on screen.
pub const WHEEL_KEYCODES: [u32; 9] = [
    keycode::CALL,
    keycode::ENDCALL,
    keycode::HEADSETHOOK,
    keycode::MEDIA_PLAY_PAUSE,
    keycode::MEDIA_STOP,
    keycode::MEDIA_NEXT,
    keycode::MEDIA_PREVIOUS,
    keycode::MEDIA_PLAY,
    keycode::MEDIA_PAUSE,
];

/// The keys to bind: the [`wanted`](WHEEL_KEYCODES) ones the head unit
/// [`supported`] (its `supported_keycodes`), in the head unit's order,
/// without repeats. Binding a key the head unit doesn't have can make it
/// refuse the whole binding.
#[must_use]
pub fn keys_to_bind(supported: &[u32], wanted: &[u32]) -> Vec<u32> {
    let mut keys = Vec::new();
    for &code in supported {
        if wanted.contains(&code) && !keys.contains(&code) {
            keys.push(code);
        }
    }
    keys
}

/// One hardware key going down or up.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct KeyPress {
    /// Android `KeyEvent` key code ([`keycode`]).
    pub code: u32,
    /// `true` going down (and again while held, on some head units), `false` coming up.
    pub down: bool,
    /// The head unit's meta state (modifier keys), 0 without one.
    pub meta: u32,
    /// The head unit says the key has been held for a long press.
    pub long_press: bool,
}

/// Hardware key events from the head unit.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KeyInput {
    /// Head unit timestamp (its own clock).
    pub timestamp: u64,
    /// The keys, in the order the head unit sent them.
    pub keys: Vec<KeyPress>,
    /// Rotary knob and other relative or absolute events, which rustauto
    /// doesn't use. Counts only.
    pub other: usize,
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
    /// Hardware keys (and knob events, counted only).
    Keys(KeyInput),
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

/// The `BINDING_REQUEST` payload asking for [`keys`](keys_to_bind); empty
/// binds none (touches only). A code too large for the wire's `int32` is left
/// out.
#[must_use]
pub fn binding_request(keys: &[u32]) -> Bytes {
    encode_proto(
        msg_id::BINDING_REQUEST,
        &wifi::BindingRequest {
            scan_codes: keys.iter().filter_map(|&k| i32::try_from(k).ok()).collect(),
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
                .map(|b| {
                    b.button_events
                        .iter()
                        .map(|e| KeyPress {
                            code: e.scan_code,
                            down: e.is_pressed,
                            meta: e.meta.unwrap_or(0),
                            long_press: e.long_press.unwrap_or(false),
                        })
                        .collect()
                })
                .unwrap_or_default();
            let other = ind
                .relative_input_event
                .as_ref()
                .map_or(0, |r| r.relative_input_events.len())
                .saturating_add(
                    ind.absolute_input_event
                        .as_ref()
                        .map_or(0, |a| a.absolute_input_events.len()),
                );
            Ok(InputMessage::Keys(KeyInput {
                timestamp: ind.timestamp,
                keys,
                other,
            }))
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
        let bytes = binding_request(&[]);
        assert_eq!(&bytes[..2], &[0x80, 0x02]);
        let req = wifi::BindingRequest::decode(&bytes[2..]).expect("decodes");
        assert!(req.scan_codes.is_empty());
    }

    #[test]
    fn binding_request_carries_the_keys() {
        let bytes = binding_request(&[keycode::MEDIA_NEXT, keycode::CALL, u32::MAX]);
        let req = wifi::BindingRequest::decode(&bytes[2..]).expect("decodes");
        // u32::MAX doesn't fit the wire's int32 and is left out.
        assert_eq!(req.scan_codes, vec![87, 5]);
    }

    #[test]
    fn binds_only_wanted_keys_the_head_unit_has() {
        // A typical head unit: home, back, call, end call, the D-pad, search,
        // media keys, voice assist, and the rotary knob (65536). The voice
        // keys (84 and 231) stay with the car.
        let supported = [
            3, 4, 5, 6, 19, 20, 21, 22, 23, 84, 85, 87, 88, 231, 65536, 85,
        ];
        assert_eq!(
            keys_to_bind(&supported, &WHEEL_KEYCODES),
            vec![5, 6, 85, 87, 88]
        );
        assert!(keys_to_bind(&[], &WHEEL_KEYCODES).is_empty());
        assert!(keys_to_bind(&supported, &[]).is_empty());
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
    fn decodes_button_events() {
        let bytes = encode_proto(
            msg_id::INPUT_EVENT_INDICATION,
            &wifi::InputEventIndication {
                timestamp: 99,
                disp_channel: None,
                touch_event: None,
                button_event: Some(wifi::ButtonEvents {
                    button_events: vec![
                        wifi::ButtonEvent {
                            scan_code: keycode::MEDIA_NEXT,
                            is_pressed: true,
                            meta: Some(0),
                            long_press: Some(false),
                        },
                        wifi::ButtonEvent {
                            scan_code: keycode::MEDIA_NEXT,
                            is_pressed: false,
                            meta: None,
                            long_press: None,
                        },
                    ],
                }),
                absolute_input_event: None,
                relative_input_event: Some(wifi::RelativeInputEvents {
                    relative_input_events: vec![wifi::RelativeInputEvent {
                        scan_code: 65536,
                        delta: -1,
                    }],
                }),
            },
        );
        let InputMessage::Keys(keys) = decode(&bytes).expect("decodes") else {
            panic!("expected keys");
        };
        assert_eq!(keys.timestamp, 99);
        assert_eq!(keys.other, 1);
        assert_eq!(
            keys.keys,
            vec![
                KeyPress {
                    code: 87,
                    down: true,
                    meta: 0,
                    long_press: false
                },
                KeyPress {
                    code: 87,
                    down: false,
                    meta: 0,
                    long_press: false
                },
            ]
        );
        let InputMessage::Keys(two) = decode(&indication(None, 2)).expect("decodes") else {
            panic!("expected keys");
        };
        assert_eq!(two.keys.len(), 2);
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
            InputMessage::Keys(KeyInput {
                timestamp: 0,
                keys: Vec::new(),
                other: 0
            })
        );
        assert!(decode(&[0x80, 0x01, 0xff, 0xff, 0xff]).is_err());
        assert!(decode(&[0x80, 0x03, 0x08]).is_err());
    }
}
