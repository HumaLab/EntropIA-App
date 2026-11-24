//! T1 local data model: SQLite store (rusqlite, bundled) in the app data
//! dir, plus the Tauri commands the UI will call. No UI in this task.

pub mod commands;
pub mod db;
pub mod logic;
pub mod models;

#[cfg(test)]
mod tests;

pub use logic::{ConsentUpdate, Store};
