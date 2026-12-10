//! mDNS advert so phones find the PC on the LAN (docs/remote-protocol.md, "Discovery").
//!
//! Service `_autotyper._tcp.local.`, instance = the user's `pc_name`, TXT `v=2` and `id=<pc_id>`
//! only. The mDNS host name is derived from the PC id, never the computer's real name. A hit is
//! only a hint: the phone still needs the PC's key and checks `pc_id` in the handshake.

use mdns_sd::{ServiceDaemon, ServiceInfo};

pub const SERVICE_TYPE: &str = "_autotyper._tcp.local.";
/// DNS labels hold at most 63 bytes.
const MAX_LABEL: usize = 63;

/// The instance label: printable, no dots (they split labels), at most 63 bytes.
pub fn instance_name(pc_name: &str) -> String {
    let mut out = String::new();
    for c in pc_name.trim().chars() {
        let c = if c == '.' || c.is_control() { ' ' } else { c };
        if out.len() + c.len_utf8() > MAX_LABEL {
            break;
        }
        out.push(c);
    }
    let out = out.trim().to_string();
    if out.is_empty() {
        "Auto Typer PC".into()
    } else {
        out
    }
}

/// `autotyper-<first 12 hex of pc_id>.local.`
pub fn host_name(pc_id: &str) -> String {
    let short: String = pc_id
        .chars()
        .filter(char::is_ascii_alphanumeric)
        .take(12)
        .collect();
    format!("autotyper-{short}.local.")
}

/// A registered advert; dropping it unregisters and stops the responder.
pub struct Advert {
    daemon: ServiceDaemon,
    fullname: String,
}

impl Advert {
    /// Advertise on every interface. Errors (no multicast, firewall) are returned, not fatal:
    /// the remote still works by address.
    pub fn start(pc_name: &str, pc_id: &str, port: u16) -> Result<Advert, String> {
        let daemon = ServiceDaemon::new().map_err(|e| e.to_string())?;
        let txt = [("v", "2"), ("id", pc_id)];
        let info = ServiceInfo::new(
            SERVICE_TYPE,
            &instance_name(pc_name),
            &host_name(pc_id),
            "",
            port,
            &txt[..],
        )
        .map_err(|e| e.to_string())?
        .enable_addr_auto();
        let fullname = info.get_fullname().to_string();
        daemon.register(info).map_err(|e| e.to_string())?;
        Ok(Advert { daemon, fullname })
    }
}

impl Drop for Advert {
    fn drop(&mut self) {
        if let Ok(done) = self.daemon.unregister(&self.fullname) {
            let _ = done.recv_timeout(std::time::Duration::from_secs(1)); // goodbye packets
        }
        let _ = self.daemon.shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn instance_names_are_one_short_label() {
        assert_eq!(instance_name("  Desk PC  "), "Desk PC");
        assert_eq!(instance_name("my.pc\n"), "my pc");
        assert_eq!(instance_name(""), "Auto Typer PC");
        assert!(instance_name(&"é".repeat(100)).len() <= 63);
    }

    #[test]
    fn host_names_come_from_the_pc_id_not_the_computer() {
        assert_eq!(
            host_name("0123456789abcdef0123"),
            "autotyper-0123456789ab.local."
        );
    }

    /// Needs multicast on the machine running it.
    #[test]
    #[ignore]
    fn a_browser_finds_the_advert() {
        let advert = Advert::start("Test PC", "feedface", 48765).unwrap();
        let browser = ServiceDaemon::new().unwrap();
        let events = browser.browse(SERVICE_TYPE).unwrap();
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
        while std::time::Instant::now() < deadline {
            if let Ok(mdns_sd::ServiceEvent::ServiceResolved(info)) =
                events.recv_timeout(std::time::Duration::from_millis(500))
            {
                if info.get_property_val_str("id") == Some("feedface") {
                    assert_eq!(info.get_port(), 48765);
                    drop(advert);
                    return;
                }
            }
        }
        panic!("advert not found");
    }
}
