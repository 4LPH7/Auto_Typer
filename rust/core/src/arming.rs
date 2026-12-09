//! The master switch (Armed / Standby) and the kill lock: which actions may run.
//!
//! One table for every trigger — desktop hotkeys and buttons, clipboard capture
//! and the phone remote — so the rules can't drift between them.

/// Why an action was refused.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Refusal {
    /// Auto Typer is on Standby: nothing may start typing.
    Standby,
    /// The kill switch fired: only the desktop may arm again.
    RearmAtPc,
}

impl Refusal {
    pub fn code(self) -> &'static str {
        match self {
            Refusal::Standby => "standby",
            Refusal::RearmAtPc => "rearm_at_pc",
        }
    }

    pub fn message(self) -> &'static str {
        match self {
            Refusal::Standby => "Auto Typer is on standby; switch it on first",
            Refusal::RearmAtPc => "after a kill, re-arm Auto Typer at the PC",
        }
    }
}

/// Where a request came from. Only the desktop can clear a kill.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Source {
    Desktop,
    Phone,
}

/// Whether `action` may run. Actions that start or continue typing need the
/// switch on; stopping, pausing, killing and disarming always work; arming after
/// a kill is desktop-only. Unknown actions are treated as typing (refused on
/// Standby), so a new trigger fails safe until it is added here.
pub fn check(action: &str, armed: bool, kill_lock: bool, source: Source) -> Result<(), Refusal> {
    match action {
        "pause" | "stop" | "kill" | "disarm" | "clipboard" | "load" => Ok(()),
        "arm" if kill_lock && source == Source::Phone => Err(Refusal::RearmAtPc),
        "arm" => Ok(()),
        _ if armed => Ok(()),
        _ => Err(Refusal::Standby),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use Source::{Desktop, Phone};

    #[test]
    fn typing_needs_the_switch_on() {
        for action in ["start", "resume", "capture", "type"] {
            assert_eq!(check(action, true, false, Phone), Ok(()));
            assert_eq!(check(action, false, false, Desktop), Err(Refusal::Standby));
            assert_eq!(check(action, false, true, Phone), Err(Refusal::Standby));
        }
    }

    #[test]
    fn stopping_always_works() {
        for action in ["pause", "stop", "kill", "disarm", "clipboard", "load"] {
            assert_eq!(check(action, false, true, Phone), Ok(()));
        }
    }

    #[test]
    fn only_the_desktop_re_arms_after_a_kill() {
        assert_eq!(check("arm", false, true, Phone), Err(Refusal::RearmAtPc));
        assert_eq!(check("arm", false, true, Desktop), Ok(()));
        assert_eq!(check("arm", false, false, Phone), Ok(()));
    }

    #[test]
    fn unknown_actions_fail_safe() {
        assert_eq!(
            check("teleport", false, false, Desktop),
            Err(Refusal::Standby)
        );
    }
}
