//! Protocol v2 handshake and sessions, without sockets (see docs/remote-protocol.md).
//!
//! 1. Phone → PC, cleartext: [`Hello`] with a fresh nonce, an ephemeral P-256 key, and a tag that
//!    says which paired device this is (or `"enroll"` with a one-time code).
//! 2. PC → phone, cleartext: [`Challenge`] with its own nonce and ephemeral key, or [`Reject`].
//! 3. Both derive one AES-256-GCM key per direction ([`crypto::session_keys`]). Every later message
//!    is a sealed frame with a counter; the first frame each way (`auth`, `welcome`) proves both
//!    sides hold the secret before any text is sent.

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use serde::{Deserialize, Serialize};

use crate::crypto::{self, Ephemeral, FrameError};

pub const VERSION: u32 = 2;
pub const MODE_ENROLL: &str = "enroll";
pub const MODE_DEVICE: &str = "device";

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Hello {
    pub v: u32,
    pub mode: String,
    /// `"enroll"`, or [`crypto::device_tag`] of the device key and `cn`.
    pub tag: String,
    /// Client nonce, 32 bytes, base64.
    pub cn: String,
    /// Client ephemeral P-256 public key, SEC1 uncompressed, base64.
    pub cpub: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Challenge {
    pub v: u32,
    pub pc_id: String,
    pub sn: String,
    pub spub: String,
}

/// Sent in the clear instead of a [`Challenge`], then the PC closes the connection.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Reject {
    /// No paired device matches the tag (unpaired, revoked, or the PC forgot it).
    UnknownDevice,
    /// Too many failed handshakes from this address: wait a minute.
    LockedOut,
    /// No enrollment code is open, or it expired.
    EnrollExpired,
    /// Not a handshake this PC understands.
    BadHello,
}

impl Reject {
    pub fn code(self) -> &'static str {
        match self {
            Reject::UnknownDevice => "unknown_device",
            Reject::LockedOut => "locked_out",
            Reject::EnrollExpired => "enroll_expired",
            Reject::BadHello => "bad_hello",
        }
    }

    /// The WebSocket close code that goes with it.
    pub fn close_code(self) -> u16 {
        match self {
            Reject::UnknownDevice => 4401,
            Reject::LockedOut => 4429,
            Reject::EnrollExpired => 4410,
            Reject::BadHello => 4400,
        }
    }
}

fn decode(field: &str) -> Option<Vec<u8>> {
    B64.decode(field).ok()
}

pub fn encode(bytes: &[u8]) -> String {
    B64.encode(bytes)
}

/// The transcript every key is bound to: version, mode, tag, both nonces, both public keys, pc id.
fn transcript(
    hello: &Hello,
    challenge: &Challenge,
    cn: &[u8],
    cpub: &[u8],
    sn: &[u8],
    spub: &[u8],
) -> [u8; 32] {
    let v = hello.v.to_string();
    crypto::transcript_hash(&[
        v.as_bytes(),
        hello.mode.as_bytes(),
        hello.tag.as_bytes(),
        cn,
        cpub,
        challenge.pc_id.as_bytes(),
        sn,
        spub,
    ])
}

/// One direction-keyed, counter-checked encrypted session.
pub struct Session {
    send_key: [u8; 32],
    recv_key: [u8; 32],
    send_counter: u64,
    recv_counter: u64,
}

impl Session {
    pub fn seal(&mut self, plaintext: &[u8]) -> Vec<u8> {
        let frame = crypto::seal(&self.send_key, self.send_counter, plaintext);
        self.send_counter += 1;
        frame
    }

    pub fn open(&mut self, frame: &[u8]) -> Result<Vec<u8>, FrameError> {
        let plain = crypto::open(&self.recv_key, self.recv_counter, frame)?;
        self.recv_counter += 1;
        Ok(plain)
    }
}

/// What the PC knows about whoever said hello.
pub enum Peer {
    /// A paired device, identified by its id.
    Device(String),
    /// A phone using the open enrollment code.
    Enrolling,
}

/// PC side: answer a [`Hello`]. `find_device(tag, cn)` returns the paired device whose key makes
/// that tag, as (device id, key); `enroll` is the open enrollment secret, if any.
pub fn accept(
    hello: &Hello,
    pc_id: &str,
    find_device: impl Fn(&str, &[u8]) -> Option<(String, [u8; 32])>,
    enroll: Option<[u8; 32]>,
) -> Result<(Challenge, Session, Peer), Reject> {
    if hello.v != VERSION {
        return Err(Reject::BadHello);
    }
    let cn = decode(&hello.cn)
        .filter(|n| n.len() == 32)
        .ok_or(Reject::BadHello)?;
    let cpub = decode(&hello.cpub).ok_or(Reject::BadHello)?;
    let (secret, peer) = match hello.mode.as_str() {
        MODE_ENROLL => (enroll.ok_or(Reject::EnrollExpired)?, Peer::Enrolling),
        MODE_DEVICE => {
            let (id, key) = find_device(&hello.tag, &cn).ok_or(Reject::UnknownDevice)?;
            (key, Peer::Device(id))
        }
        _ => return Err(Reject::BadHello),
    };
    let ephemeral = Ephemeral::new();
    let shared = ephemeral.agree(&cpub).ok_or(Reject::BadHello)?;
    let sn = crypto::random_bytes::<32>();
    let challenge = Challenge {
        v: VERSION,
        pc_id: pc_id.to_string(),
        sn: encode(&sn),
        spub: encode(&ephemeral.public),
    };
    let th = transcript(hello, &challenge, &cn, &cpub, &sn, &ephemeral.public);
    let (c2s, s2c) = crypto::session_keys(&secret, &shared, &cn, &sn, &th);
    let session = Session {
        send_key: s2c,
        recv_key: c2s,
        send_counter: 0,
        recv_counter: 0,
    };
    Ok((challenge, session, peer))
}

/// Phone side (also used by tests): a hello waiting for its challenge.
pub struct ClientHello {
    pub hello: Hello,
    ephemeral: Ephemeral,
    cn: [u8; 32],
    secret: [u8; 32],
}

impl ClientHello {
    /// A hello for a paired device with its key.
    pub fn device(device_key: [u8; 32]) -> Self {
        let cn = crypto::random_bytes::<32>();
        Self::new(
            MODE_DEVICE,
            crypto::device_tag(&device_key, &cn),
            cn,
            device_key,
        )
    }

    /// A hello for enrollment with the (canonical) code from the PC's screen.
    pub fn enroll(canonical_code: &str) -> Self {
        let cn = crypto::random_bytes::<32>();
        Self::new(
            MODE_ENROLL,
            MODE_ENROLL.to_string(),
            cn,
            crypto::enroll_secret(canonical_code),
        )
    }

    fn new(mode: &str, tag: String, cn: [u8; 32], secret: [u8; 32]) -> Self {
        let ephemeral = Ephemeral::new();
        let hello = Hello {
            v: VERSION,
            mode: mode.to_string(),
            tag,
            cn: encode(&cn),
            cpub: encode(&ephemeral.public),
        };
        ClientHello {
            hello,
            ephemeral,
            cn,
            secret,
        }
    }

    /// Finish with the PC's challenge. `expected_pc_id` guards against talking to another PC.
    pub fn finish(self, challenge: &Challenge, expected_pc_id: Option<&str>) -> Option<Session> {
        if challenge.v != VERSION || expected_pc_id.is_some_and(|id| id != challenge.pc_id) {
            return None;
        }
        let sn = decode(&challenge.sn).filter(|n| n.len() == 32)?;
        let spub = decode(&challenge.spub)?;
        let shared = self.ephemeral.agree(&spub)?;
        let th = transcript(
            &self.hello,
            challenge,
            &self.cn,
            &self.ephemeral.public,
            &sn,
            &spub,
        );
        let (c2s, s2c) = crypto::session_keys(&self.secret, &shared, &self.cn, &sn, &th);
        Some(Session {
            send_key: c2s,
            recv_key: s2c,
            send_counter: 0,
            recv_counter: 0,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pc_with_device(key: [u8; 32]) -> impl Fn(&str, &[u8]) -> Option<(String, [u8; 32])> {
        move |tag, cn| (crypto::device_tag(&key, cn) == tag).then(|| ("phone-1".to_string(), key))
    }

    #[test]
    fn a_paired_device_gets_working_sessions_both_ways() {
        let key = crypto::random_bytes::<32>();
        let client = ClientHello::device(key);
        let (challenge, mut pc, peer) =
            accept(&client.hello, "pc-1", pc_with_device(key), None).unwrap();
        assert!(matches!(peer, Peer::Device(ref id) if id == "phone-1"));
        let mut phone = client.finish(&challenge, Some("pc-1")).unwrap();
        let auth = phone.seal(b"{\"type\":\"auth\"}");
        assert_eq!(pc.open(&auth).unwrap(), b"{\"type\":\"auth\"}");
        let welcome = pc.seal(b"{\"type\":\"welcome\"}");
        assert_eq!(phone.open(&welcome).unwrap(), b"{\"type\":\"welcome\"}");
        // A frame can't be replayed, or sent back the other way.
        assert!(pc.open(&auth).is_err());
        assert!(pc.open(&welcome).is_err());
    }

    #[test]
    fn a_wrong_key_fails_at_the_first_frame() {
        let client = ClientHello::device([1u8; 32]);
        // The PC finds a device for the tag but holds a different key (e.g. a forged tag).
        let forged = |_: &str, _: &[u8]| Some(("phone-1".to_string(), [2u8; 32]));
        let (challenge, mut pc, _) = accept(&client.hello, "pc-1", forged, None).unwrap();
        let mut phone = client.finish(&challenge, None).unwrap();
        assert!(pc.open(&phone.seal(b"auth")).is_err());
    }

    #[test]
    fn unknown_tags_and_closed_enrollment_are_rejected() {
        let client = ClientHello::device([1u8; 32]);
        assert_eq!(
            accept(&client.hello, "pc-1", |_, _| None, None).err(),
            Some(Reject::UnknownDevice)
        );
        let enrolling = ClientHello::enroll("ABCDEFGHJKMNPQRSTVWX");
        assert_eq!(
            accept(&enrolling.hello, "pc-1", |_, _| None, None).err(),
            Some(Reject::EnrollExpired)
        );
    }

    #[test]
    fn enrollment_works_only_with_the_code_on_screen() {
        let code = crypto::make_enroll_code();
        let open_secret = crypto::enroll_secret(&code);
        let right = ClientHello::enroll(&code);
        let (challenge, mut pc, peer) =
            accept(&right.hello, "pc-1", |_, _| None, Some(open_secret)).unwrap();
        assert!(matches!(peer, Peer::Enrolling));
        let mut phone = right.finish(&challenge, None).unwrap();
        assert!(pc.open(&phone.seal(b"auth")).is_ok());

        let wrong = ClientHello::enroll("ABCDEFGHJKMNPQRSTVWX");
        let (challenge, mut pc, _) =
            accept(&wrong.hello, "pc-1", |_, _| None, Some(open_secret)).unwrap();
        let mut phone = wrong.finish(&challenge, None).unwrap();
        assert!(pc.open(&phone.seal(b"auth")).is_err());
    }

    #[test]
    fn a_different_pc_or_version_is_refused_by_the_phone() {
        let key = [3u8; 32];
        let client = ClientHello::device(key);
        let (challenge, _, _) =
            accept(&client.hello, "pc-other", pc_with_device(key), None).unwrap();
        assert!(client.finish(&challenge, Some("pc-1")).is_none());
        let mut old = ClientHello::device(key).hello;
        old.v = 1;
        assert_eq!(
            accept(&old, "pc-1", pc_with_device(key), None).err(),
            Some(Reject::BadHello)
        );
    }

    #[test]
    fn a_tampered_handshake_breaks_the_keys() {
        // An attacker who changes the cleartext mode or nonce gets keys nobody else has.
        let key = [4u8; 32];
        let client = ClientHello::device(key);
        let (mut challenge, mut pc, _) =
            accept(&client.hello, "pc-1", pc_with_device(key), None).unwrap();
        challenge.pc_id = "pc-1 ".into();
        let mut phone = client.finish(&challenge, None).unwrap();
        assert!(pc.open(&phone.seal(b"auth")).is_err());
    }
}
