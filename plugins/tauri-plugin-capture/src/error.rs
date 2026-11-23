use serde::ser::{Serialize, Serializer};

/// Alias for `Result<T, Error>` used throughout this crate.
pub type Result<T> = std::result::Result<T, Error>;

/// Errors that can occur while recording.
#[derive(Debug, thiserror::Error)]
#[non_exhaustive]
pub enum Error {
    /// An error forwarded from the Tauri core.
    #[error(transparent)]
    Tauri(#[from] tauri::Error),
    /// An I/O error.
    #[error(transparent)]
    Io(#[from] std::io::Error),
    /// A JSON serialization error.
    #[error(transparent)]
    Json(#[from] serde_json::Error),
    /// Forwarding a request to, or receiving a response from, the mobile plugin failed.
    #[cfg(target_os = "android")]
    #[error(transparent)]
    PluginInvoke(#[from] tauri::plugin::mobile::PluginInvokeError),
    /// The command is not supported on this platform (desktop builds).
    #[error("unsupported on this platform")]
    UnsupportedPlatform,
}

impl Serialize for Error {
    fn serialize<S>(&self, serializer: S) -> std::result::Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        serializer.serialize_str(self.to_string().as_ref())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unsupported_error_message_is_stable() {
        let err = Error::UnsupportedPlatform;
        assert_eq!(err.to_string(), "unsupported on this platform");
        assert_eq!(
            serde_json::to_value(&err).unwrap(),
            serde_json::Value::String("unsupported on this platform".to_string())
        );
    }
}
