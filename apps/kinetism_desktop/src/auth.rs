//! Who is using the app. The role comes from `profiles.role` in Supabase,
//! never from a selector in the interface: the database decides what each
//! role may read or change.

use crate::supabase::client::{ErrorKind, SupabaseClient, UserInfo};
use crate::supabase::config::SupabaseConfig;
use serde_json::Value;
use tokio::sync::mpsc::{UnboundedReceiver, unbounded_channel};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Role {
    Patient,
    Physiotherapist,
}

impl Role {
    pub fn from_key(key: &str) -> Option<Role> {
        match key {
            "patient" => Some(Role::Patient),
            "physiotherapist" => Some(Role::Physiotherapist),
            _ => None,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Role::Patient => "Patient",
            Role::Physiotherapist => "Physiotherapist",
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Identity {
    pub user: UserInfo,
    pub role: Role,
    pub full_name: String,
}

pub struct SignedIn {
    pub identity: Identity,
    pub client: SupabaseClient,
}

pub enum Phase {
    /// Supabase is not configured: the app works on this computer only.
    LocalOnly,
    /// Configuration exists but is unusable (shown, not ignored).
    Unavailable(String),
    SignedOut,
    Busy,
    SignedIn(Identity),
}

/// Shown after sign-up when the project requires email confirmation.
pub const CONFIRM_EMAIL_NOTICE: &str =
    "Account created. Open the confirmation email we sent you, then sign in here.";

/// A new password must be at least this long.
pub const MIN_PASSWORD_CHARS: usize = 10;

/// Why a sign-up form cannot be sent yet, if so.
pub fn sign_up_problem(email: &str, password: &str, again: &str) -> Option<&'static str> {
    let email = email.trim();
    if email.is_empty() || !email.contains('@') || email.starts_with('@') || email.ends_with('@') {
        Some("Enter a valid email address.")
    } else if password.chars().count() < MIN_PASSWORD_CHARS {
        Some("Choose a password of at least 10 characters.")
    } else if password != again {
        Some("The two passwords are not the same.")
    } else {
        None
    }
}

pub struct Auth {
    pub phase: Phase,
    pub email: String,
    pub password: String,
    /// The sign-up form is shown instead of the sign-in form.
    pub signing_up: bool,
    pub password_again: String,
    /// A plain message that is not an error (for example "check your email").
    pub notice: Option<String>,
    pub error: Option<String>,
    client: Option<SupabaseClient>,
    inbox: Option<UnboundedReceiver<Result<SignedIn, String>>>,
}

impl Auth {
    /// `demo` and `KINETISM_OFFLINE` runs never contact Supabase.
    pub fn new(local_only: bool) -> Self {
        let (phase, client) = if local_only {
            (Phase::LocalOnly, None)
        } else {
            match SupabaseConfig::load() {
                Ok(None) => (Phase::LocalOnly, None),
                Ok(Some(cfg)) => (Phase::SignedOut, Some(SupabaseClient::new(cfg))),
                Err(e) => (Phase::Unavailable(e.to_string()), None),
            }
        };
        Self {
            phase,
            email: String::new(),
            password: String::new(),
            signing_up: false,
            password_again: String::new(),
            notice: None,
            error: None,
            client,
            inbox: None,
        }
    }

    pub fn needs_login(&self) -> bool {
        !matches!(self.phase, Phase::LocalOnly | Phase::SignedIn(_))
    }

    pub fn identity(&self) -> Option<&Identity> {
        match &self.phase {
            Phase::SignedIn(id) => Some(id),
            _ => None,
        }
    }

    pub fn role(&self) -> Option<Role> {
        self.identity().map(|i| i.role)
    }

    /// Start signing in with what was typed. The password is cleared at once.
    pub fn submit(&mut self, runtime: &tokio::runtime::Handle, ctx: &eframe::egui::Context) {
        let Some(client) = self.client.clone() else {
            return;
        };
        if !matches!(self.phase, Phase::SignedOut) {
            return;
        }
        let email = self.email.trim().to_string();
        let password = std::mem::take(&mut self.password);
        if email.is_empty() || password.is_empty() {
            self.error = Some("Enter your email and password.".into());
            return;
        }
        self.error = None;
        self.phase = Phase::Busy;
        let (tx, rx) = unbounded_channel();
        self.inbox = Some(rx);
        let ctx = ctx.clone();
        runtime.spawn(async move {
            let _ = tx.send(sign_in(client, &email, &password).await);
            ctx.request_repaint();
        });
    }

    /// Create a patient login with what was typed, then sign in with it. The
    /// account is always a patient; the clinic links it to a record afterwards.
    pub fn submit_sign_up(
        &mut self,
        runtime: &tokio::runtime::Handle,
        ctx: &eframe::egui::Context,
    ) {
        let Some(client) = self.client.clone() else {
            return;
        };
        if !matches!(self.phase, Phase::SignedOut) {
            return;
        }
        let email = self.email.trim().to_string();
        let password = std::mem::take(&mut self.password);
        let again = std::mem::take(&mut self.password_again);
        if let Some(problem) = sign_up_problem(&email, &password, &again) {
            self.error = Some(problem.into());
            return;
        }
        self.error = None;
        self.notice = None;
        self.phase = Phase::Busy;
        let (tx, rx) = unbounded_channel();
        self.inbox = Some(rx);
        let ctx = ctx.clone();
        runtime.spawn(async move {
            let _ = tx.send(sign_up(client, &email, &password).await);
            ctx.request_repaint();
        });
    }

    /// A finished sign-in, if one arrived.
    pub fn poll(&mut self) -> Option<SignedIn> {
        let result = self.inbox.as_mut()?.try_recv().ok()?;
        self.inbox = None;
        match result {
            Ok(signed_in) => {
                self.phase = Phase::SignedIn(signed_in.identity.clone());
                self.password.clear();
                Some(signed_in)
            }
            Err(message) if message == CONFIRM_EMAIL_NOTICE => {
                self.phase = Phase::SignedOut;
                self.signing_up = false;
                self.error = None;
                self.notice = Some(message);
                None
            }
            Err(message) => {
                self.phase = Phase::SignedOut;
                self.error = Some(message);
                None
            }
        }
    }

    /// End the session. The client forgets its tokens even if the server cannot
    /// be reached.
    pub fn sign_out(&mut self, runtime: &tokio::runtime::Handle) {
        if let Some(client) = self.client.clone() {
            runtime.spawn(async move { client.sign_out().await });
        }
        self.phase = Phase::SignedOut;
        self.password.clear();
        self.error = None;
    }
}

async fn sign_up(client: SupabaseClient, email: &str, password: &str) -> Result<SignedIn, String> {
    use crate::supabase::client::SignUpOutcome;
    match client.sign_up(email, password).await {
        Ok(SignUpOutcome::ConfirmEmail) => Err(CONFIRM_EMAIL_NOTICE.to_string()),
        Ok(SignUpOutcome::SignedIn(_)) => sign_in(client, email, password).await,
        Err(e) => Err(match e.kind {
            ErrorKind::Offline => "Cannot reach Supabase. Check your internet connection.".into(),
            _ => e.message,
        }),
    }
}

async fn sign_in(client: SupabaseClient, email: &str, password: &str) -> Result<SignedIn, String> {
    let user = client
        .sign_in_password(email, password)
        .await
        .map_err(|e| match e.kind {
            ErrorKind::Unauthorized | ErrorKind::Invalid
                if e.message.to_lowercase().contains("not confirmed") =>
            {
                "Confirm your email first: open the message we sent you, then sign in.".to_string()
            }
            ErrorKind::Unauthorized | ErrorKind::Invalid => {
                "Email or password is not correct.".to_string()
            }
            ErrorKind::Offline => "Cannot reach Supabase. Check your internet connection.".into(),
            _ => e.message,
        })?;
    // A physiotherapist can also read their patients' profiles: ask for our own.
    let own = profile_filter(&user.id);
    let rows = client
        .select(
            "profiles",
            &[("select", "role,full_name"), ("id", own.as_str())],
        )
        .await
        .map_err(|e| {
            format!(
                "Signed in, but your profile could not be read: {}",
                e.message
            )
        })?;
    let identity = identity_from_profile(user, rows.first());
    match identity {
        Ok(identity) => Ok(SignedIn { identity, client }),
        Err(message) => {
            client.sign_out().await;
            Err(message)
        }
    }
}

pub fn profile_filter(user_id: &str) -> String {
    format!("eq.{user_id}")
}

/// An unknown or missing role is refused: the app never guesses one.
pub fn identity_from_profile(user: UserInfo, row: Option<&Value>) -> Result<Identity, String> {
    let row = row.ok_or("Your account has no profile yet. Ask the project administrator.")?;
    let role = row
        .get("role")
        .and_then(Value::as_str)
        .and_then(Role::from_key)
        .ok_or("Your account has no valid role. Ask the project administrator.")?;
    let full_name = row
        .get("full_name")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    Ok(Identity {
        user,
        role,
        full_name,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn a_sign_up_form_is_checked_before_anything_is_sent() {
        let ok = "correct-horse-battery";
        assert_eq!(sign_up_problem("a@example.test", ok, ok), None);
        for (email, pw, again) in [
            ("", ok, ok),
            ("no-at-sign", ok, ok),
            ("@example.test", ok, ok),
            ("a@example.test", "short", "short"),
            ("a@example.test", ok, "correct-horse-battery!"),
        ] {
            assert!(sign_up_problem(email, pw, again).is_some(), "{email} {pw}");
        }
        assert_eq!(MIN_PASSWORD_CHARS, 10);
    }

    #[test]
    fn needing_email_confirmation_is_a_notice_not_an_error_and_returns_to_sign_in() {
        let mut auth = Auth::new(true);
        auth.phase = Phase::Busy;
        auth.signing_up = true;
        let (tx, rx) = unbounded_channel();
        auth.inbox = Some(rx);
        tx.send(Err(CONFIRM_EMAIL_NOTICE.to_string())).unwrap();
        assert!(auth.poll().is_none());
        assert!(matches!(auth.phase, Phase::SignedOut));
        assert!(!auth.signing_up, "back to the sign-in form");
        assert_eq!(auth.notice.as_deref(), Some(CONFIRM_EMAIL_NOTICE));
        assert!(auth.error.is_none());
        // A real failure stays an error.
        auth.phase = Phase::Busy;
        let (tx, rx) = unbounded_channel();
        auth.inbox = Some(rx);
        tx.send(Err("Password should be at least 6 characters".into()))
            .unwrap();
        assert!(auth.poll().is_none());
        assert!(auth.error.is_some());
    }

    fn user() -> UserInfo {
        UserInfo {
            id: "u1".into(),
            email: Some("a@example.test".into()),
        }
    }

    #[test]
    fn the_role_is_read_from_the_profile() {
        let row = json!({"role": "physiotherapist", "full_name": "Pat"});
        let id = identity_from_profile(user(), Some(&row)).unwrap();
        assert_eq!(id.role, Role::Physiotherapist);
        assert_eq!(id.full_name, "Pat");
    }

    #[test]
    fn a_missing_or_unknown_role_is_refused_not_defaulted() {
        assert!(identity_from_profile(user(), None).is_err());
        for role in [json!({"role": "admin"}), json!({}), json!({"role": null})] {
            assert!(
                identity_from_profile(user(), Some(&role)).is_err(),
                "{role}"
            );
        }
    }

    #[test]
    fn the_profile_lookup_asks_for_the_signed_in_users_own_row() {
        // Regression: an unfiltered read returned an assigned patient's
        // profile first, so a physiotherapist was shown as a patient.
        assert_eq!(profile_filter("u1"), "eq.u1");
    }

    #[test]
    fn a_local_only_run_never_asks_for_a_login() {
        let auth = Auth::new(true);
        assert!(!auth.needs_login());
        assert!(matches!(auth.phase, Phase::LocalOnly));
    }
}
