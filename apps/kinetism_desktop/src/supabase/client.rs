//! Supabase Auth and PostgREST over HTTPS.
//!
//! * Signs in with email and password and refreshes the session before it
//!   expires. Every data request carries the signed-in user's token, so the
//!   database policies decide what is allowed; the app only holds the
//!   publishable key.
//! * Never logs or prints tokens: `Session` redacts its secrets in `Debug`, and
//!   server messages are cut to a short length.
//! * A success reply must be well-formed JSON. A captive portal answering `200`
//!   with HTML is an error, never a saved record.
//! * Inserts are idempotent through a unique `client_id`, so retries do not
//!   duplicate records.

use super::config::SupabaseConfig;
use chrono::{DateTime, Duration as ChronoDuration, Utc};
use reqwest::StatusCode;
use serde_json::{Value, json};
use std::fmt;
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// Refresh when the access token has less than this left.
const REFRESH_MARGIN: ChronoDuration = ChronoDuration::seconds(60);
const MAX_MESSAGE_CHARS: usize = 300;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ErrorKind {
    /// No network, DNS failure or timeout: retry later, keep the data queued.
    Offline,
    /// Not signed in, wrong password or an expired session.
    Unauthorized,
    /// Signed in, but the database policy refuses this.
    Forbidden,
    NotFound,
    Conflict,
    /// The request or the reply was not acceptable.
    Invalid,
    Server,
}

/// What creating an account led to.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum SignUpOutcome {
    /// The project does not require email confirmation: signed in at once.
    SignedIn(UserInfo),
    /// The person must open the confirmation email before signing in.
    ConfirmEmail,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SbError {
    pub kind: ErrorKind,
    pub message: String,
}

impl SbError {
    fn new(kind: ErrorKind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
        }
    }

    /// Worth retrying without user action.
    pub fn is_retryable(&self) -> bool {
        matches!(self.kind, ErrorKind::Offline | ErrorKind::Server)
    }
}

impl fmt::Display for SbError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

#[derive(Clone)]
struct Session {
    access_token: String,
    refresh_token: String,
    expires_at: DateTime<Utc>,
    user_id: String,
    email: Option<String>,
}

impl fmt::Debug for Session {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Session")
            .field("user_id", &self.user_id)
            .field("expires_at", &self.expires_at)
            .field("tokens", &"<hidden>")
            .finish()
    }
}

/// Who is signed in. Contains no tokens.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UserInfo {
    pub id: String,
    pub email: Option<String>,
}

#[derive(Clone)]
pub struct SupabaseClient {
    http: reqwest::Client,
    config: SupabaseConfig,
    session: Arc<Mutex<Option<Session>>>,
}

fn network_error(e: reqwest::Error) -> SbError {
    if e.is_connect() || e.is_timeout() || e.is_request() {
        SbError::new(
            ErrorKind::Offline,
            "Cannot reach Supabase (offline or timed out)",
        )
    } else {
        SbError::new(ErrorKind::Invalid, "Unreadable reply from Supabase")
    }
}

/// Short, human text from an error body. Never echoes request data.
fn server_message(body: &Value, status: StatusCode) -> String {
    let text = ["error_description", "msg", "message", "error"]
        .iter()
        .find_map(|k| body.get(*k).and_then(Value::as_str))
        .map_or_else(|| format!("HTTP {}", status.as_u16()), str::to_string);
    text.chars().take(MAX_MESSAGE_CHARS).collect()
}

fn classify(status: StatusCode, body: &Value, auth_endpoint: bool) -> SbError {
    let message = server_message(body, status);
    let code = body.get("code").and_then(Value::as_str).unwrap_or("");
    let kind = if code == "42501" {
        ErrorKind::Forbidden
    } else if auth_endpoint && matches!(status.as_u16(), 400 | 401 | 422) {
        ErrorKind::Unauthorized
    } else {
        match status.as_u16() {
            401 => ErrorKind::Unauthorized,
            403 => ErrorKind::Forbidden,
            404 => ErrorKind::NotFound,
            409 => ErrorKind::Conflict,
            400 | 406 | 422 => ErrorKind::Invalid,
            s if s >= 500 => ErrorKind::Server,
            408 | 429 => ErrorKind::Offline,
            _ => ErrorKind::Invalid,
        }
    };
    SbError::new(kind, message)
}

fn parse_session(body: &Value, now: DateTime<Utc>) -> Result<Session, SbError> {
    let text = |v: &Value, k: &str| v.get(k).and_then(Value::as_str).map(str::to_string);
    let bad = || SbError::new(ErrorKind::Invalid, "Unexpected sign-in reply from Supabase");
    let access_token = text(body, "access_token").ok_or_else(bad)?;
    let refresh_token = text(body, "refresh_token").ok_or_else(bad)?;
    let expires_in = body
        .get("expires_in")
        .and_then(Value::as_i64)
        .filter(|s| *s > 0)
        .ok_or_else(bad)?;
    let user = body.get("user").ok_or_else(bad)?;
    let user_id = text(user, "id").ok_or_else(bad)?;
    Ok(Session {
        access_token,
        refresh_token,
        expires_at: now + ChronoDuration::seconds(expires_in),
        user_id,
        email: text(user, "email"),
    })
}

impl SupabaseClient {
    pub fn new(config: SupabaseConfig) -> Self {
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(15))
            .build()
            .unwrap_or_default();
        Self {
            http,
            config,
            session: Arc::new(Mutex::new(None)),
        }
    }

    pub fn user(&self) -> Option<UserInfo> {
        self.session.lock().ok()?.as_ref().map(|s| UserInfo {
            id: s.user_id.clone(),
            email: s.email.clone(),
        })
    }

    pub fn is_signed_in(&self) -> bool {
        self.user().is_some()
    }

    fn set_session(&self, session: Option<Session>) {
        if let Ok(mut guard) = self.session.lock() {
            *guard = session;
        }
    }

    fn url(&self, path: &str) -> String {
        format!("{}{path}", self.config.url)
    }

    fn keyed(&self, request: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        request.header("apikey", &self.config.publishable_key)
    }

    async fn call(
        &self,
        request: reqwest::RequestBuilder,
        auth_endpoint: bool,
    ) -> Result<Value, SbError> {
        let response = request.send().await.map_err(network_error)?;
        let status = response.status();
        let bytes = response.bytes().await.map_err(network_error)?;
        let body = serde_json::from_slice::<Value>(&bytes).ok();
        if status.is_success() {
            // Required: JSON. HTML from a captive portal is not an acknowledgement.
            body.ok_or_else(|| {
                SbError::new(ErrorKind::Invalid, "Supabase sent a reply that is not JSON")
            })
        } else {
            Err(classify(
                status,
                &body.unwrap_or(Value::Null),
                auth_endpoint,
            ))
        }
    }

    async fn token_request(&self, grant: &str, payload: Value) -> Result<Session, SbError> {
        let request = self
            .keyed(self.http.post(self.url("/auth/v1/token")))
            .query(&[("grant_type", grant)])
            .json(&payload);
        let body = self.call(request, true).await?;
        parse_session(&body, Utc::now())
    }

    /// Sign in with email and password.
    pub async fn sign_in_password(&self, email: &str, password: &str) -> Result<UserInfo, SbError> {
        let session = self
            .token_request("password", json!({ "email": email, "password": password }))
            .await?;
        let info = UserInfo {
            id: session.user_id.clone(),
            email: session.email.clone(),
        };
        self.set_session(Some(session));
        Ok(info)
    }

    /// Create a patient login with email and password (Supabase Auth). The
    /// account is always a patient: the role cannot be chosen here.
    pub async fn sign_up(&self, email: &str, password: &str) -> Result<SignUpOutcome, SbError> {
        let request = self
            .keyed(self.http.post(self.url("/auth/v1/signup")))
            .json(&json!({ "email": email, "password": password }));
        let body = self.call(request, true).await?;
        if body.get("access_token").is_some() {
            let session = parse_session(&body, Utc::now())?;
            let info = UserInfo {
                id: session.user_id.clone(),
                email: session.email.clone(),
            };
            self.set_session(Some(session));
            Ok(SignUpOutcome::SignedIn(info))
        } else if body.get("id").is_some() || body.get("user").is_some() {
            Ok(SignUpOutcome::ConfirmEmail)
        } else {
            Err(SbError::new(
                ErrorKind::Invalid,
                "Unexpected sign-up reply from Supabase",
            ))
        }
    }

    /// Call a database function as the signed-in user.
    pub async fn rpc(&self, function: &str, args: &Value) -> Result<Value, SbError> {
        let token = self.access_token().await?;
        let request = self
            .keyed(
                self.http
                    .post(self.url(&format!("/rest/v1/rpc/{function}"))),
            )
            .bearer_auth(token)
            .json(args);
        self.call(request, false).await
    }

    /// Use the refresh token. A rejected refresh token ends the session.
    pub async fn refresh(&self) -> Result<(), SbError> {
        let token = self
            .session
            .lock()
            .ok()
            .and_then(|s| s.as_ref().map(|s| s.refresh_token.clone()))
            .ok_or_else(|| SbError::new(ErrorKind::Unauthorized, "Not signed in"))?;
        match self
            .token_request("refresh_token", json!({ "refresh_token": token }))
            .await
        {
            Ok(session) => {
                self.set_session(Some(session));
                Ok(())
            }
            Err(e) => {
                if e.kind == ErrorKind::Unauthorized {
                    self.set_session(None);
                }
                Err(e)
            }
        }
    }

    /// Always ends the local session, even when the server cannot be reached.
    pub async fn sign_out(&self) {
        let token = self
            .session
            .lock()
            .ok()
            .and_then(|s| s.as_ref().map(|s| s.access_token.clone()));
        self.set_session(None);
        if let Some(token) = token {
            let request = self
                .keyed(self.http.post(self.url("/auth/v1/logout")))
                .bearer_auth(token);
            let _ = request.send().await;
        }
    }

    /// The access token, refreshed first when it is about to expire.
    async fn access_token(&self) -> Result<String, SbError> {
        let due = {
            let guard = self
                .session
                .lock()
                .map_err(|_| SbError::new(ErrorKind::Invalid, "Session lock poisoned"))?;
            let session = guard
                .as_ref()
                .ok_or_else(|| SbError::new(ErrorKind::Unauthorized, "Not signed in"))?;
            session.expires_at - Utc::now() < REFRESH_MARGIN
        };
        if due {
            self.refresh().await?;
        }
        self.session
            .lock()
            .ok()
            .and_then(|s| s.as_ref().map(|s| s.access_token.clone()))
            .ok_or_else(|| SbError::new(ErrorKind::Unauthorized, "Not signed in"))
    }

    async fn rest(
        &self,
        method: reqwest::Method,
        table: &str,
        query: &[(&str, &str)],
        prefer: Option<&str>,
        body: Option<&Value>,
    ) -> Result<Vec<Value>, SbError> {
        let token = self.access_token().await?;
        let mut request = self
            .keyed(
                self.http
                    .request(method, self.url(&format!("/rest/v1/{table}"))),
            )
            .bearer_auth(token)
            .query(query);
        if let Some(prefer) = prefer {
            request = request.header("Prefer", prefer);
        }
        if let Some(body) = body {
            request = request.json(body);
        }
        match self.call(request, false).await? {
            Value::Array(rows) => Ok(rows),
            _ => Err(SbError::new(
                ErrorKind::Invalid,
                "Supabase sent an unexpected reply",
            )),
        }
    }

    /// Read rows. `query` uses PostgREST filters, e.g. `("patient_id", "eq.<uuid>")`.
    pub async fn select(&self, table: &str, query: &[(&str, &str)]) -> Result<Vec<Value>, SbError> {
        self.rest(reqwest::Method::GET, table, query, None, None)
            .await
    }

    /// Insert one row once. A second upload of the same `client_id` is accepted
    /// without creating a duplicate; the result is `true` when a row was created.
    pub async fn insert_once(&self, table: &str, row: &Value) -> Result<bool, SbError> {
        let rows = self
            .rest(
                reqwest::Method::POST,
                table,
                &[("on_conflict", "client_id")],
                Some("return=representation,resolution=ignore-duplicates"),
                Some(row),
            )
            .await?;
        Ok(!rows.is_empty())
    }

    /// Insert without a `client_id` key (server-generated rows such as plans).
    pub async fn insert(&self, table: &str, row: &Value) -> Result<Vec<Value>, SbError> {
        self.rest(
            reqwest::Method::POST,
            table,
            &[],
            Some("return=representation"),
            Some(row),
        )
        .await
    }

    /// Update rows matching `filter`. An empty result means the policies hid
    /// every row or none matched: callers must not treat that as saved.
    pub async fn update(
        &self,
        table: &str,
        filter: &[(&str, &str)],
        changes: &Value,
    ) -> Result<Vec<Value>, SbError> {
        self.rest(
            reqwest::Method::PATCH,
            table,
            filter,
            Some("return=representation"),
            Some(changes),
        )
        .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    type Seen = Arc<Mutex<Vec<String>>>;

    /// One canned reply per connection, in order. Records the raw requests.
    async fn mock(replies: Vec<(u16, &'static str)>) -> (SupabaseConfig, Seen) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let seen: Seen = Arc::default();
        let log = seen.clone();
        tokio::spawn(async move {
            for (status, body) in replies {
                let Ok((mut socket, _)) = listener.accept().await else {
                    return;
                };
                let mut buf = Vec::new();
                let mut chunk = [0u8; 4096];
                loop {
                    let n = socket.read(&mut chunk).await.unwrap_or(0);
                    if n == 0 {
                        break;
                    }
                    buf.extend_from_slice(&chunk[..n]);
                    let text = String::from_utf8_lossy(&buf).to_string();
                    if let Some(split) = text.find("\r\n\r\n") {
                        let length = text[..split]
                            .to_lowercase()
                            .lines()
                            .find_map(|l| l.strip_prefix("content-length:").map(str::to_string))
                            .and_then(|v| v.trim().parse::<usize>().ok())
                            .unwrap_or(0);
                        if buf.len() >= split + 4 + length {
                            break;
                        }
                    }
                }
                log.lock()
                    .unwrap()
                    .push(String::from_utf8_lossy(&buf).to_string());
                let reply = format!(
                    "HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = socket.write_all(reply.as_bytes()).await;
                let _ = socket.shutdown().await;
            }
        });
        let config = SupabaseConfig {
            url: format!("http://127.0.0.1:{port}"),
            publishable_key: "sb_publishable_test".into(),
        };
        (config, seen)
    }

    const SESSION: &str = r#"{"access_token":"ACCESS-1","refresh_token":"REFRESH-1","expires_in":3600,"user":{"id":"u-1","email":"patient@example.test"}}"#;

    #[tokio::test]
    async fn signing_up_without_a_session_asks_for_email_confirmation() {
        let (config, seen) = mock(vec![(
            200,
            r#"{"id":"u-9","email":"new@example.test","confirmation_sent_at":"2026-12-01T00:00:00Z"}"#,
        )])
        .await;
        let client = SupabaseClient::new(config);
        let outcome = client.sign_up("new@example.test", "a-long-password").await;
        assert_eq!(outcome, Ok(SignUpOutcome::ConfirmEmail));
        assert!(!client.is_signed_in(), "no session before confirming");
        let request = seen.lock().unwrap()[0].clone();
        assert!(request.starts_with("POST /auth/v1/signup"));
        assert!(!request.contains("role"), "the role is never sent");
    }

    #[tokio::test]
    async fn signing_up_with_auto_confirm_signs_the_new_patient_in() {
        let (config, _seen) = mock(vec![(200, SESSION)]).await;
        let client = SupabaseClient::new(config);
        let outcome = client.sign_up("patient@example.test", "pw").await.unwrap();
        assert!(matches!(outcome, SignUpOutcome::SignedIn(u) if u.id == "u-1"));
        assert!(client.is_signed_in());
    }

    #[tokio::test]
    async fn a_refused_sign_up_reports_the_servers_reason() {
        let (config, _seen) = mock(vec![(
            422,
            r#"{"code":422,"msg":"Password should be at least 6 characters"}"#,
        )])
        .await;
        let client = SupabaseClient::new(config);
        let err = client.sign_up("a@example.test", "x").await.unwrap_err();
        assert!(err.message.contains("Password"), "{}", err.message);
        assert!(!client.is_signed_in());
    }

    #[tokio::test]
    async fn a_database_function_call_carries_the_user_token_and_returns_its_json() {
        let (config, seen) = mock(vec![(200, SESSION), (200, r#"{"status":"invalid"}"#)]).await;
        let client = SupabaseClient::new(config);
        client
            .sign_in_password("p@example.test", "pw")
            .await
            .unwrap();
        let reply = client
            .rpc("claim_patient_invite", &json!({"p_token": "AAAA"}))
            .await
            .unwrap();
        assert_eq!(reply["status"], "invalid");
        let request = seen.lock().unwrap()[1].clone();
        assert!(request.starts_with("POST /rest/v1/rpc/claim_patient_invite"));
        assert!(request.contains("ACCESS-1"));
    }

    #[tokio::test]
    async fn signing_in_stores_the_user_and_sends_only_the_publishable_key() {
        let (config, seen) = mock(vec![(200, SESSION)]).await;
        let client = SupabaseClient::new(config);
        let user = client
            .sign_in_password("patient@example.test", "pw")
            .await
            .unwrap();
        assert_eq!(user.id, "u-1");
        assert!(client.is_signed_in());
        let request = seen.lock().unwrap()[0].clone();
        assert!(request.starts_with("POST /auth/v1/token?grant_type=password"));
        assert!(
            request
                .to_lowercase()
                .contains("apikey: sb_publishable_test")
        );
    }

    #[tokio::test]
    async fn a_wrong_password_is_unauthorized_and_leaves_nobody_signed_in() {
        let (config, _) = mock(vec![(
            400,
            r#"{"error_description":"Invalid login credentials"}"#,
        )])
        .await;
        let client = SupabaseClient::new(config);
        let err = client
            .sign_in_password("a@example.test", "bad")
            .await
            .unwrap_err();
        assert_eq!(err.kind, ErrorKind::Unauthorized);
        assert!(!client.is_signed_in());
    }

    #[tokio::test]
    async fn data_requests_carry_the_user_token_and_reject_html_replies() {
        let (config, seen) = mock(vec![
            (200, SESSION),
            (200, r#"[{"id":"p1"}]"#),
            (200, "<html>captive portal</html>"),
        ])
        .await;
        let client = SupabaseClient::new(config);
        client
            .sign_in_password("a@example.test", "pw")
            .await
            .unwrap();
        let rows = client
            .select("patients", &[("select", "*"), ("id", "eq.p1")])
            .await
            .unwrap();
        assert_eq!(rows.len(), 1);
        let request = seen.lock().unwrap()[1].clone();
        assert!(
            request.starts_with("GET /rest/v1/patients?select=%2A&id=eq.p1")
                || request.starts_with("GET /rest/v1/patients?select=*&id=eq.p1")
        );
        assert!(request.contains("ACCESS-1"));
        let err = client.select("patients", &[]).await.unwrap_err();
        assert_eq!(err.kind, ErrorKind::Invalid, "an HTML 200 is not a success");
    }

    #[tokio::test]
    async fn requests_without_a_session_never_reach_the_network() {
        let (config, seen) = mock(vec![]).await;
        let client = SupabaseClient::new(config);
        let err = client.select("patients", &[]).await.unwrap_err();
        assert_eq!(err.kind, ErrorKind::Unauthorized);
        assert!(seen.lock().unwrap().is_empty());
    }

    #[tokio::test]
    async fn an_expiring_token_is_refreshed_first_and_the_new_one_is_used() {
        let (config, seen) = mock(vec![
            (
                200,
                r#"{"access_token":"ACCESS-OLD","refresh_token":"REFRESH-OLD","expires_in":30,"user":{"id":"u-1"}}"#,
            ),
            (
                200,
                r#"{"access_token":"ACCESS-NEW","refresh_token":"REFRESH-NEW","expires_in":3600,"user":{"id":"u-1"}}"#,
            ),
            (200, "[]"),
        ])
        .await;
        let client = SupabaseClient::new(config);
        client
            .sign_in_password("a@example.test", "pw")
            .await
            .unwrap();
        client.select("patients", &[]).await.unwrap();
        let seen = seen.lock().unwrap();
        assert!(seen[1].starts_with("POST /auth/v1/token?grant_type=refresh_token"));
        assert!(seen[1].contains("REFRESH-OLD"));
        assert!(seen[2].contains("ACCESS-NEW") && !seen[2].contains("ACCESS-OLD"));
    }

    #[tokio::test]
    async fn a_rejected_refresh_token_ends_the_session() {
        let (config, _) = mock(vec![
            (
                200,
                r#"{"access_token":"A","refresh_token":"R","expires_in":10,"user":{"id":"u-1"}}"#,
            ),
            (400, r#"{"error_description":"Invalid Refresh Token"}"#),
        ])
        .await;
        let client = SupabaseClient::new(config);
        client
            .sign_in_password("a@example.test", "pw")
            .await
            .unwrap();
        let err = client.select("patients", &[]).await.unwrap_err();
        assert_eq!(err.kind, ErrorKind::Unauthorized);
        assert!(!client.is_signed_in());
    }

    #[tokio::test]
    async fn an_unreachable_server_is_offline_and_retryable() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let client = SupabaseClient::new(SupabaseConfig {
            url: format!("http://127.0.0.1:{port}"),
            publishable_key: "sb_publishable_test".into(),
        });
        let err = client
            .sign_in_password("a@example.test", "pw")
            .await
            .unwrap_err();
        assert_eq!(err.kind, ErrorKind::Offline);
        assert!(err.is_retryable());
    }

    #[tokio::test]
    async fn insert_once_is_idempotent_and_reports_whether_a_row_was_created() {
        let (config, seen) = mock(vec![
            (200, SESSION),
            (201, r#"[{"id":"new"}]"#),
            (201, "[]"),
        ])
        .await;
        let client = SupabaseClient::new(config);
        client
            .sign_in_password("a@example.test", "pw")
            .await
            .unwrap();
        let row = json!({"client_id": "dev-1-session-1", "reps": 8});
        assert!(client.insert_once("game_sessions", &row).await.unwrap());
        assert!(
            !client.insert_once("game_sessions", &row).await.unwrap(),
            "the retry of the same client_id creates nothing"
        );
        let request = seen.lock().unwrap()[1].to_lowercase();
        assert!(request.starts_with("post /rest/v1/game_sessions?on_conflict=client_id"));
        assert!(request.contains("resolution=ignore-duplicates"));
    }

    #[tokio::test]
    async fn policy_refusals_are_forbidden_not_saved_and_do_not_echo_the_request() {
        let (config, _) = mock(vec![
            (200, SESSION),
            (
                403,
                r#"{"code":"42501","message":"new row violates row-level security policy for table \"game_sessions\""}"#,
            ),
        ])
        .await;
        let client = SupabaseClient::new(config);
        client
            .sign_in_password("a@example.test", "pw")
            .await
            .unwrap();
        let err = client
            .insert_once(
                "game_sessions",
                &json!({"client_id": "x", "secret": "SHOULD-NOT-ECHO"}),
            )
            .await
            .unwrap_err();
        assert_eq!(err.kind, ErrorKind::Forbidden);
        assert!(!err.message.contains("SHOULD-NOT-ECHO"));
    }

    #[tokio::test]
    async fn an_update_that_matches_no_visible_row_returns_nothing_for_the_caller_to_check() {
        let (config, _) = mock(vec![(200, SESSION), (200, "[]")]).await;
        let client = SupabaseClient::new(config);
        client
            .sign_in_password("a@example.test", "pw")
            .await
            .unwrap();
        let rows = client
            .update(
                "exercise_plans",
                &[("id", "eq.p")],
                &json!({"status": "approved"}),
            )
            .await
            .unwrap();
        assert!(
            rows.is_empty(),
            "a hidden row must not look like an approval"
        );
    }

    #[tokio::test]
    async fn sign_out_clears_the_session_even_when_the_server_is_unreachable() {
        let (config, _) = mock(vec![(200, SESSION)]).await;
        let client = SupabaseClient::new(config);
        client
            .sign_in_password("a@example.test", "pw")
            .await
            .unwrap();
        client.sign_out().await;
        assert!(!client.is_signed_in());
    }

    #[test]
    fn session_debug_output_contains_no_tokens() {
        let session = parse_session(&serde_json::from_str(SESSION).unwrap(), Utc::now()).unwrap();
        let shown = format!("{session:?}");
        assert!(!shown.contains("ACCESS-1") && !shown.contains("REFRESH-1"));
    }

    #[test]
    fn a_malformed_sign_in_reply_is_rejected() {
        let body = json!({"access_token": "x"});
        assert_eq!(
            parse_session(&body, Utc::now()).unwrap_err().kind,
            ErrorKind::Invalid
        );
    }
}
