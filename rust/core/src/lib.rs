//! Pure core of Auto Typer: tokenizer, settings, typing engine, and phone-remote
//! protocol. No Python and no OS calls; the PyO3 layer in `auto_typer_py` and the
//! Python GUI supply those through traits and callbacks.

pub mod arming;
pub mod config;
pub mod crypto;
pub mod discovery;
pub mod engine;
pub mod keys;
pub mod pairing;
pub mod protocol;
pub mod remote;
pub mod server;
