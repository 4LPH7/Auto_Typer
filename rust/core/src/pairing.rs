//! Paired phones and the one-time enrollment code (protocol v2).
//!
//! The code on the PC's screen is only good for enrolling one phone within its time limit. The PC
//! then gives that phone its own random device key, which every later session uses, so seeing the
//! screen once gives nothing later. A device stays `pending` until its first login with that key;
//! until then a retried enrollment with the same code gets the same key back (the first reply may
//! have been lost), without asking the user again.

use std::time::{Duration, Instant};

use crate::crypto;

pub const ENROLL_TTL: Duration = Duration::from_secs(10 * 60);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Device {
    pub id: String,
    pub name: String,
    pub key: [u8; 32],
    /// False until the phone first logs in with its key.
    pub active: bool,
}

impl Device {
    /// A new device with a random id and key.
    pub fn new(name: &str) -> Self {
        Device {
            id: crypto::hex(&crypto::random_bytes::<8>()),
            name: name.chars().take(64).collect(),
            key: crypto::random_bytes::<32>(),
            active: false,
        }
    }
}

struct Enrollment {
    secret: [u8; 32],
    expires: Instant,
    /// The device this code produced, once the user approved it.
    issued: Option<String>,
}

#[derive(Default)]
pub struct Registry {
    devices: Vec<Device>,
    enrollment: Option<Enrollment>,
}

impl Registry {
    pub fn new(devices: Vec<Device>) -> Self {
        Registry {
            devices,
            enrollment: None,
        }
    }

    pub fn devices(&self) -> &[Device] {
        &self.devices
    }

    /// Open a new enrollment code (closing any previous one). Returns the canonical code.
    pub fn begin_enrollment(&mut self, now: Instant) -> String {
        let code = crypto::make_enroll_code();
        self.enrollment = Some(Enrollment {
            secret: crypto::enroll_secret(&code),
            expires: now + ENROLL_TTL,
            issued: None,
        });
        code
    }

    pub fn cancel_enrollment(&mut self) {
        self.enrollment = None;
    }

    /// The secret of the open, unexpired code, if any.
    pub fn enroll_secret(&self, now: Instant) -> Option<[u8; 32]> {
        self.enrollment
            .as_ref()
            .filter(|e| now < e.expires)
            .map(|e| e.secret)
    }

    /// The device an enrollment already produced and that hasn't logged in yet (a retry).
    pub fn pending_enrolled(&self) -> Option<&Device> {
        let id = self.enrollment.as_ref()?.issued.as_ref()?;
        self.devices.iter().find(|d| &d.id == id && !d.active)
    }

    /// Record the device an approved enrollment produced. The caller has persisted it already.
    pub fn issue(&mut self, device: Device) {
        if let Some(enrollment) = self.enrollment.as_mut() {
            enrollment.issued = Some(device.id.clone());
        }
        self.devices.retain(|d| d.id != device.id);
        self.devices.push(device);
    }

    /// Find the paired device whose key produces `tag` for this nonce. Every device is checked,
    /// with a constant-time compare, so timing doesn't reveal which (if any) matched.
    pub fn find(&self, tag: &str, client_nonce: &[u8]) -> Option<(String, [u8; 32])> {
        let mut found = None;
        for device in &self.devices {
            let expected = crypto::device_tag(&device.key, client_nonce);
            if constant_time_eq(expected.as_bytes(), tag.as_bytes()) {
                found = Some((device.id.clone(), device.key));
            }
        }
        found
    }

    /// The first login with a device key: the device is active and its enrollment code is spent.
    /// Returns true if this was the first login.
    pub fn activate(&mut self, id: &str) -> bool {
        let Some(device) = self.devices.iter_mut().find(|d| d.id == id) else {
            return false;
        };
        let first = !device.active;
        device.active = true;
        if self
            .enrollment
            .as_ref()
            .is_some_and(|e| e.issued.as_deref() == Some(id))
        {
            self.enrollment = None;
        }
        first
    }

    /// Forget a device. Returns true if it was paired.
    pub fn revoke(&mut self, id: &str) -> bool {
        let before = self.devices.len();
        self.devices.retain(|d| d.id != id);
        before != self.devices.len()
    }
}

pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_code_works_until_it_expires_or_is_cancelled() {
        let mut registry = Registry::default();
        let now = Instant::now();
        let code = registry.begin_enrollment(now);
        assert_eq!(
            registry.enroll_secret(now),
            Some(crypto::enroll_secret(&code))
        );
        assert_eq!(registry.enroll_secret(now + ENROLL_TTL), None);
        registry.cancel_enrollment();
        assert_eq!(registry.enroll_secret(now), None);
    }

    #[test]
    fn a_new_code_replaces_the_old_one() {
        let mut registry = Registry::default();
        let now = Instant::now();
        let first = registry.begin_enrollment(now);
        let second = registry.begin_enrollment(now);
        assert_ne!(first, second);
        assert_eq!(
            registry.enroll_secret(now),
            Some(crypto::enroll_secret(&second))
        );
    }

    #[test]
    fn a_retry_gets_the_same_device_until_it_logs_in() {
        let mut registry = Registry::default();
        let now = Instant::now();
        registry.begin_enrollment(now);
        let device = Device::new("Pixel");
        registry.issue(device.clone());
        assert_eq!(registry.pending_enrolled(), Some(&device));
        assert!(registry.activate(&device.id));
        // The first login spends the code.
        assert_eq!(registry.enroll_secret(now), None);
        assert_eq!(registry.pending_enrolled(), None);
        assert!(!registry.activate(&device.id));
    }

    #[test]
    fn devices_are_found_by_their_tag_and_revoke_forgets_them() {
        let a = Device::new("A");
        let b = Device::new("B");
        let mut registry = Registry::new(vec![a.clone(), b.clone()]);
        let cn = [9u8; 32];
        let tag = crypto::device_tag(&b.key, &cn);
        assert_eq!(registry.find(&tag, &cn), Some((b.id.clone(), b.key)));
        assert_eq!(registry.find(&tag, &[8u8; 32]), None); // the tag is per nonce
        assert!(registry.revoke(&b.id));
        assert_eq!(registry.find(&tag, &cn), None);
        assert!(!registry.revoke(&b.id));
        assert_eq!(registry.devices(), &[a]);
    }
}
