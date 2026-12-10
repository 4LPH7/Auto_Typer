//! Cryptography for the phone remote (protocol v2). See docs/remote-protocol.md.
//!
//! - Enrollment codes: 20 Crockford base32 characters (100 bits), canonicalized the same way on
//!   every side before key derivation.
//! - Session keys: HKDF-SHA256 over (pairing secret ‖ P-256 ECDH shared secret), salted with both
//!   nonces and bound to a transcript hash of the cleartext handshake. One key per direction.
//! - Frames: `counter (u64 BE) ‖ AES-256-GCM(key, nonce = 0^32 ‖ counter, aad = "at2" ‖ counter)`.
//!   Receivers accept only the next counter, so replayed, reordered or dropped frames fail.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use p256::ecdh::EphemeralSecret;
use p256::PublicKey;
use rand::Rng;
use sha2::{Digest, Sha256};

pub const CROCKFORD: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
pub const CODE_LENGTH: usize = 20;
const ENROLL_SALT: &[u8] = b"autotyper-enroll-v2";
const LABEL_C2S: &[u8] = b"at2 c2s";
const LABEL_S2C: &[u8] = b"at2 s2c";
const AAD_PREFIX: &[u8] = b"at2";

/// Why a frame was rejected. Every failure closes the connection.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FrameError {
    TooShort,
    /// Not the counter that comes next: a replay, a reorder or a dropped frame.
    WrongCounter,
    /// The tag did not verify: wrong key, a tampered frame, or a frame from the other direction.
    BadTag,
}

/// A new enrollment code: 20 random Crockford base32 characters.
pub fn make_enroll_code() -> String {
    let mut rng = rand::rng();
    (0..CODE_LENGTH)
        .map(|_| CROCKFORD[rng.random_range(0..CROCKFORD.len())] as char)
        .collect()
}

/// Show a code in groups of five: `XXXXX-XXXXX-XXXXX-XXXXX`.
pub fn group_code(code: &str) -> String {
    code.as_bytes()
        .chunks(5)
        .map(|c| String::from_utf8_lossy(c).into_owned())
        .collect::<Vec<_>>()
        .join("-")
}

/// The canonical form of a typed or scanned code, or None if it isn't one.
/// Drops dashes and spaces, uppercases, reads I and L as 1 and O as 0.
pub fn canonical_code(raw: &str) -> Option<String> {
    let mut out = String::with_capacity(CODE_LENGTH);
    for c in raw.chars() {
        let c = match c.to_ascii_uppercase() {
            '-' | ' ' => continue,
            'I' | 'L' => '1',
            'O' => '0',
            other => other,
        };
        if !c.is_ascii() || !CROCKFORD.contains(&(c as u8)) {
            return None;
        }
        out.push(c);
    }
    (out.len() == CODE_LENGTH).then_some(out)
}

/// The secret an enrollment session is keyed with, from the canonical code.
pub fn enroll_secret(canonical: &str) -> [u8; 32] {
    let mut out = [0u8; 32];
    Hkdf::<Sha256>::new(Some(ENROLL_SALT), canonical.as_bytes())
        .expand(b"", &mut out)
        .expect("32 bytes is a valid HKDF-SHA256 length");
    out
}

/// The per-session device tag: `HMAC-SHA256(device_key, client_nonce)[..16]` as hex.
/// It changes every session, so a passive listener can't link a phone's sessions.
pub fn device_tag(device_key: &[u8], client_nonce: &[u8]) -> String {
    let mut mac =
        <Hmac<Sha256> as Mac>::new_from_slice(device_key).expect("HMAC takes any key length");
    mac.update(client_nonce);
    hex(&mac.finalize().into_bytes()[..16])
}

/// SHA-256 over the cleartext handshake fields: `"at2"` then each field as u16 BE length ‖ bytes.
/// Raw bytes, never JSON, so every implementation hashes the same thing.
pub fn transcript_hash(fields: &[&[u8]]) -> [u8; 32] {
    let mut hash = Sha256::new();
    hash.update(AAD_PREFIX);
    for field in fields {
        let len = u16::try_from(field.len()).expect("handshake fields are short");
        hash.update(len.to_be_bytes());
        hash.update(field);
    }
    hash.finalize().into()
}

/// One key per direction from the pairing secret, the ECDH shared secret, both nonces and the
/// transcript hash.
pub fn session_keys(
    secret: &[u8; 32],
    ecdh_shared: &[u8],
    client_nonce: &[u8],
    server_nonce: &[u8],
    transcript: &[u8; 32],
) -> ([u8; 32], [u8; 32]) {
    let salt = [client_nonce, server_nonce].concat();
    let ikm = [secret.as_slice(), ecdh_shared].concat();
    let hkdf = Hkdf::<Sha256>::new(Some(&salt), &ikm);
    let mut c2s = [0u8; 32];
    let mut s2c = [0u8; 32];
    hkdf.expand(&[LABEL_C2S, transcript].concat(), &mut c2s)
        .expect("valid length");
    hkdf.expand(&[LABEL_S2C, transcript].concat(), &mut s2c)
        .expect("valid length");
    (c2s, s2c)
}

fn nonce_and_aad(counter: u64) -> ([u8; 12], Vec<u8>) {
    let mut nonce = [0u8; 12];
    nonce[4..].copy_from_slice(&counter.to_be_bytes());
    let aad = [AAD_PREFIX, &counter.to_be_bytes()].concat();
    (nonce, aad)
}

/// Seal `plaintext` as frame number `counter`.
pub fn seal(key: &[u8; 32], counter: u64, plaintext: &[u8]) -> Vec<u8> {
    let (nonce, aad) = nonce_and_aad(counter);
    let sealed = Aes256Gcm::new(key.into())
        .encrypt(
            &Nonce::from(nonce),
            Payload {
                msg: plaintext,
                aad: &aad,
            },
        )
        .expect("AES-GCM sealing can't fail for in-memory data");
    [counter.to_be_bytes().as_slice(), &sealed].concat()
}

/// Open a frame that must be number `expected`.
pub fn open(key: &[u8; 32], expected: u64, frame: &[u8]) -> Result<Vec<u8>, FrameError> {
    if frame.len() < 8 + 16 {
        return Err(FrameError::TooShort);
    }
    let counter = u64::from_be_bytes(frame[..8].try_into().expect("8 bytes"));
    if counter != expected {
        return Err(FrameError::WrongCounter);
    }
    let (nonce, aad) = nonce_and_aad(counter);
    Aes256Gcm::new(key.into())
        .decrypt(
            &Nonce::from(nonce),
            Payload {
                msg: &frame[8..],
                aad: &aad,
            },
        )
        .map_err(|_| FrameError::BadTag)
}

/// An ephemeral P-256 key pair for one handshake.
pub struct Ephemeral {
    secret: EphemeralSecret,
    /// SEC1 uncompressed public key (65 bytes).
    pub public: Vec<u8>,
}

impl Ephemeral {
    pub fn new() -> Self {
        let secret = EphemeralSecret::random(&mut p256::elliptic_curve::rand_core::OsRng);
        let public = secret.public_key().to_sec1_bytes().to_vec();
        Ephemeral { secret, public }
    }

    /// The shared secret with the peer's SEC1 public key, or None if it isn't a valid point.
    pub fn agree(&self, peer_public: &[u8]) -> Option<[u8; 32]> {
        let peer = PublicKey::from_sec1_bytes(peer_public).ok()?;
        let shared = self.secret.diffie_hellman(&peer);
        Some((*shared.raw_secret_bytes()).into())
    }
}

impl Default for Ephemeral {
    fn default() -> Self {
        Self::new()
    }
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// Random bytes from the OS-seeded generator (nonces, device keys, ids).
pub fn random_bytes<const N: usize>() -> [u8; N] {
    let mut out = [0u8; N];
    rand::rng().fill(&mut out[..]);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn unhex(s: &str) -> Vec<u8> {
        (0..s.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
            .collect()
    }

    #[test]
    fn codes_canonicalize_the_same_way_everywhere() {
        assert_eq!(
            canonical_code("abcde-fghjk mnpqr-stvwx").as_deref(),
            Some("ABCDEFGHJKMNPQRSTVWX")
        );
        // Look-alikes: I/L read as 1, O as 0.
        assert_eq!(
            canonical_code("ILO00-00000-00000-00000").as_deref(),
            Some("11000000000000000000")
        );
        assert_eq!(canonical_code("ABCDE"), None); // too short
        assert_eq!(canonical_code("ABCDE-FGHJK-MNPQR-STVWU"), None); // U isn't Crockford
        let made = make_enroll_code();
        assert_eq!(canonical_code(&group_code(&made)), Some(made));
    }

    #[test]
    fn hkdf_matches_rfc_5869_case_1() {
        let ikm = unhex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        let salt = unhex("000102030405060708090a0b0c");
        let info = unhex("f0f1f2f3f4f5f6f7f8f9");
        let mut okm = [0u8; 42];
        Hkdf::<Sha256>::new(Some(&salt), &ikm)
            .expand(&info, &mut okm)
            .unwrap();
        assert_eq!(
            hex(&okm),
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
        );
    }

    #[test]
    fn frames_open_only_in_order_with_the_right_key() {
        let key = [7u8; 32];
        let first = seal(&key, 0, b"{\"type\":\"ping\"}");
        let second = seal(&key, 1, b"{\"type\":\"stop\"}");
        assert_eq!(open(&key, 0, &first).unwrap(), b"{\"type\":\"ping\"}");
        assert_eq!(open(&key, 1, &first), Err(FrameError::WrongCounter)); // replay
        assert_eq!(open(&key, 2, &second), Err(FrameError::WrongCounter)); // skipped
        assert_eq!(open(&[8u8; 32], 1, &second), Err(FrameError::BadTag)); // wrong key
        let mut tampered = second.clone();
        *tampered.last_mut().unwrap() ^= 1;
        assert_eq!(open(&key, 1, &tampered), Err(FrameError::BadTag));
        // Moving the counter changes the nonce and AAD: also rejected.
        let mut renumbered = second;
        renumbered[7] = 2;
        assert_eq!(open(&key, 2, &renumbered), Err(FrameError::BadTag));
    }

    #[test]
    fn directions_have_different_keys_so_frames_cannot_be_reflected() {
        let th = transcript_hash(&[b"2", b"device"]);
        let (c2s, s2c) = session_keys(&[1u8; 32], &[2u8; 32], &[3u8; 32], &[4u8; 32], &th);
        assert_ne!(c2s, s2c);
        let from_phone = seal(&c2s, 0, b"hello");
        assert_eq!(open(&s2c, 0, &from_phone), Err(FrameError::BadTag));
    }

    #[test]
    fn keys_depend_on_every_input() {
        let th = transcript_hash(&[b"2", b"device"]);
        let base = session_keys(&[1u8; 32], &[2u8; 32], &[3u8; 32], &[4u8; 32], &th);
        let other_th = transcript_hash(&[b"2", b"enroll"]);
        assert_ne!(
            base,
            session_keys(&[1u8; 32], &[2u8; 32], &[3u8; 32], &[4u8; 32], &other_th)
        );
        assert_ne!(
            base,
            session_keys(&[9u8; 32], &[2u8; 32], &[3u8; 32], &[4u8; 32], &th)
        );
        assert_ne!(
            base,
            session_keys(&[1u8; 32], &[9u8; 32], &[3u8; 32], &[4u8; 32], &th)
        );
        assert_ne!(
            base,
            session_keys(&[1u8; 32], &[2u8; 32], &[9u8; 32], &[4u8; 32], &th)
        );
    }

    #[test]
    fn the_transcript_is_length_prefixed() {
        // "ab"+"c" and "a"+"bc" must not collide.
        assert_ne!(
            transcript_hash(&[b"ab", b"c"]),
            transcript_hash(&[b"a", b"bc"])
        );
    }

    #[test]
    fn ecdh_agrees_and_rejects_bad_points() {
        let phone = Ephemeral::new();
        let pc = Ephemeral::new();
        assert_eq!(phone.public.len(), 65);
        assert_eq!(phone.agree(&pc.public), pc.agree(&phone.public));
        assert_eq!(phone.agree(&[4u8; 65]), None);
    }

    #[test]
    fn device_tags_change_with_the_nonce() {
        let key = [5u8; 32];
        assert_ne!(device_tag(&key, &[1u8; 32]), device_tag(&key, &[2u8; 32]));
        assert_eq!(device_tag(&key, &[1u8; 32]).len(), 32);
    }

    /// The same vectors are pinned in tests/v2_client.py's output and in Android's
    /// SecureChannelTest.kt, so all three implementations agree byte for byte.
    #[test]
    fn shared_vectors_match_python_and_kotlin() {
        let key: [u8; 32] = core::array::from_fn(|i| i as u8);
        let (cn, sn) = ([2u8; 32], [3u8; 32]);
        assert_eq!(
            hex(&enroll_secret("0123456789ABCDEFGHJK")),
            "2e400a91b33d4a84e3fa236e57662c84c0c4652af956f32d9ae05520077b7034"
        );
        assert_eq!(device_tag(&key, &cn), "591e135c72153a8234a6530701e17242");
        let fields: [&[u8]; 8] = [
            b"2",
            b"device",
            b"tag",
            &cn,
            b"\x04pub",
            b"pc-1",
            &sn,
            b"\x04spub",
        ];
        assert_eq!(
            hex(&transcript_hash(&fields)),
            "1b1aad210bfd485032385e47e900d7c9603818eb03110bd1d45615ee78deae7c"
        );
        let (c2s, s2c) = session_keys(&key, &[1u8; 32], &cn, &sn, &[4u8; 32]);
        assert_eq!(
            hex(&c2s),
            "975fdaec5fd7afce725fd2d7bb38dda0bdf4d85141fbf9931d92ec791747bb0c"
        );
        assert_eq!(
            hex(&s2c),
            "47572270b6c9c06ca8a934ba57e3b57d1efd90f6ce008b3c1fa11ff6911ac65a"
        );
        assert_eq!(
            hex(&seal(&key, 5, b"hello")),
            "0000000000000005f0c4ae0eac0ec4a9676e9c16d1d57d6e55c75fc607"
        );
    }
}
