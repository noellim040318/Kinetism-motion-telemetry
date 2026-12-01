//! Supabase project URL and publishable key.
//!
//! Read from `KINETISM_SUPABASE_URL` / `KINETISM_SUPABASE_KEY`, or from a local
//! `supabase.json` in the data folder (outside the repository). Nothing is
//! hard-coded. A secret or `service_role` key is refused: the desktop app only
//! ever holds the publishable key, and what a user may do is decided by the
//! database policies.

use serde::Deserialize;
use std::fmt;

pub const ENV_URL: &str = "KINETISM_SUPABASE_URL";
pub const ENV_KEY: &str = "KINETISM_SUPABASE_KEY";

#[derive(Clone, PartialEq, Eq)]
pub struct SupabaseConfig {
    pub url: String,
    pub publishable_key: String,
}

// The key is not a secret, but it never goes to logs or panics anyway.
impl fmt::Debug for SupabaseConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("SupabaseConfig")
            .field("url", &self.url)
            .field("publishable_key", &"<hidden>")
            .finish()
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum ConfigError {
    /// Only one of the two values is set.
    Incomplete(&'static str),
    BadUrl(String),
    /// A secret or service-role key must never be used in the desktop app.
    SecretKey,
    BadFile(String),
}

impl fmt::Display for ConfigError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ConfigError::Incomplete(missing) => {
                write!(f, "Supabase is half configured: {missing} is missing")
            }
            ConfigError::BadUrl(why) => write!(f, "Supabase project URL is not valid: {why}"),
            ConfigError::SecretKey => f.write_str(
                "That is a secret/service-role key. Use the publishable key; never put a secret key in the app",
            ),
            ConfigError::BadFile(why) => write!(f, "supabase.json cannot be used: {why}"),
        }
    }
}

#[derive(Deserialize)]
struct FileConfig {
    url: Option<String>,
    publishable_key: Option<String>,
}

impl SupabaseConfig {
    /// `Ok(None)` when Supabase is not configured at all (the app stays local).
    /// Environment values win over the file.
    pub fn from_sources(
        env: impl Fn(&str) -> Option<String>,
        file_text: Option<&str>,
    ) -> Result<Option<Self>, ConfigError> {
        let file = match file_text {
            Some(text) => serde_json::from_str::<FileConfig>(text)
                .map_err(|e| ConfigError::BadFile(e.to_string()))?,
            None => FileConfig {
                url: None,
                publishable_key: None,
            },
        };
        let clean = |v: Option<String>| v.map(|s| s.trim().to_string()).filter(|s| !s.is_empty());
        let url = clean(env(ENV_URL)).or(clean(file.url));
        let key = clean(env(ENV_KEY)).or(clean(file.publishable_key));
        match (url, key) {
            (None, None) => Ok(None),
            (Some(_), None) => Err(ConfigError::Incomplete("the publishable key")),
            (None, Some(_)) => Err(ConfigError::Incomplete("the project URL")),
            (Some(url), Some(key)) => {
                let url = validate_url(&url)?;
                reject_secret_key(&key)?;
                Ok(Some(Self {
                    url,
                    publishable_key: key,
                }))
            }
        }
    }

    /// Read the environment and `<data folder>/supabase.json`.
    pub fn load() -> Result<Option<Self>, ConfigError> {
        let path = crate::store::data_dir().join("supabase.json");
        let text = std::fs::read_to_string(path).ok();
        Self::from_sources(|name| std::env::var(name).ok(), text.as_deref())
    }
}

/// `https://<ref>.supabase.co`, or plain http only for a local stack.
fn validate_url(raw: &str) -> Result<String, ConfigError> {
    let url = raw.trim_end_matches('/');
    let bad = |why: &str| Err(ConfigError::BadUrl(why.into()));
    let Some((scheme, rest)) = url.split_once("://") else {
        return bad("it must start with https://");
    };
    if rest.is_empty() || rest.contains(['/', '?', '#', '@', ' ']) {
        return bad("use only the project address, with no path");
    }
    let host = rest.split(':').next().unwrap_or(rest);
    let local = matches!(host, "localhost" | "127.0.0.1");
    match scheme {
        "https" if host.ends_with(".supabase.co") && host.len() > ".supabase.co".len() => {
            Ok(url.to_string())
        }
        "http" if local => Ok(url.to_string()),
        "https" if local => Ok(url.to_string()),
        "http" => bad("plain http is only allowed for a local stack"),
        _ => bad("expected https://<project-ref>.supabase.co"),
    }
}

fn reject_secret_key(key: &str) -> Result<(), ConfigError> {
    if key.starts_with("sb_secret_") {
        return Err(ConfigError::SecretKey);
    }
    // A legacy JWT key carries its role: only `anon` is acceptable.
    let mut parts = key.split('.');
    if let (Some(_), Some(payload), Some(_), None) =
        (parts.next(), parts.next(), parts.next(), parts.next())
        && let Some(bytes) = base64url_decode(payload)
        && let Ok(claims) = serde_json::from_slice::<serde_json::Value>(&bytes)
        && claims
            .get("role")
            .and_then(|r| r.as_str())
            .is_some_and(|role| role != "anon")
    {
        return Err(ConfigError::SecretKey);
    }
    Ok(())
}

fn base64url_decode(text: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(text.len() * 3 / 4);
    let (mut acc, mut bits) = (0u32, 0u32);
    for c in text.trim_end_matches('=').bytes() {
        let v = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'-' => 62,
            b'_' => 63,
            _ => return None,
        };
        acc = (acc << 6) | u32::from(v);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn env_of(pairs: &'static [(&'static str, &'static str)]) -> impl Fn(&str) -> Option<String> {
        move |name| {
            pairs
                .iter()
                .find(|(k, _)| *k == name)
                .map(|(_, v)| v.to_string())
        }
    }

    // {"role":"anon"} and {"role":"service_role"} as unsigned test JWTs.
    const ANON: &str = "eyJhbGciOiJIUzI1NiJ9.eyJyb2xlIjoiYW5vbiJ9.sig";
    const SERVICE: &str = "eyJhbGciOiJIUzI1NiJ9.eyJyb2xlIjoic2VydmljZV9yb2xlIn0.sig";

    #[test]
    fn nothing_configured_means_local_only() {
        assert_eq!(SupabaseConfig::from_sources(|_| None, None), Ok(None));
    }

    #[test]
    fn a_half_configuration_is_an_error_not_a_silent_fallback() {
        let only_url = env_of(&[(ENV_URL, "https://abc.supabase.co")]);
        assert_eq!(
            SupabaseConfig::from_sources(only_url, None),
            Err(ConfigError::Incomplete("the publishable key"))
        );
        let only_key = env_of(&[(ENV_KEY, "sb_publishable_x")]);
        assert_eq!(
            SupabaseConfig::from_sources(only_key, None),
            Err(ConfigError::Incomplete("the project URL"))
        );
    }

    #[test]
    fn environment_wins_over_the_file_and_the_url_is_normalised() {
        let file = r#"{"url":"https://file.supabase.co","publishable_key":"sb_publishable_file"}"#;
        let env = env_of(&[(ENV_URL, " https://env.supabase.co/ ")]);
        let cfg = SupabaseConfig::from_sources(env, Some(file))
            .unwrap()
            .unwrap();
        assert_eq!(cfg.url, "https://env.supabase.co");
        assert_eq!(cfg.publishable_key, "sb_publishable_file");
    }

    #[test]
    fn only_a_project_address_or_a_local_stack_is_accepted() {
        for ok in [
            "https://abcdef.supabase.co",
            "http://127.0.0.1:54321",
            "http://localhost:54321",
        ] {
            assert!(validate_url(ok).is_ok(), "{ok}");
        }
        for bad in [
            "http://abcdef.supabase.co",
            "https://evil.example.com",
            "https://abcdef.supabase.co/rest/v1",
            "https://.supabase.co",
            "https://user@abcdef.supabase.co",
            "abcdef.supabase.co",
            "ftp://abcdef.supabase.co",
        ] {
            assert!(validate_url(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn a_secret_or_service_role_key_is_refused() {
        assert_eq!(
            reject_secret_key("sb_secret_abc"),
            Err(ConfigError::SecretKey)
        );
        assert_eq!(reject_secret_key(SERVICE), Err(ConfigError::SecretKey));
        assert!(reject_secret_key(ANON).is_ok());
        assert!(reject_secret_key("sb_publishable_abc").is_ok());
    }

    #[test]
    fn a_broken_file_is_reported() {
        assert!(matches!(
            SupabaseConfig::from_sources(|_| None, Some("{nope")),
            Err(ConfigError::BadFile(_))
        ));
    }

    #[test]
    fn debug_output_hides_the_key() {
        let cfg = SupabaseConfig {
            url: "https://abc.supabase.co".into(),
            publishable_key: "sb_publishable_visible_if_leaked".into(),
        };
        assert!(!format!("{cfg:?}").contains("visible_if_leaked"));
    }
}
