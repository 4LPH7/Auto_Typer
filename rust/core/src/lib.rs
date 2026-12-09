//! Pure core of Auto Typer: tokenizer, settings, typing engine, and phone-remote
//! protocol. No Python and no OS calls; the PyO3 layer in `auto_typer_py` and the
//! Python GUI supply those through traits and callbacks.

pub mod keys;
pub mod config;
pub mod engine;
pub mod remote;
pub mod server;
