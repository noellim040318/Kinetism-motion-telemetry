//! Patient invitations: a physiotherapist registers a patient, creates a
//! single-use code, and the patient links their own login with it.
//!
//! All rules live in the database (see
//! `supabase/migrations/20261201000001_patient_invites.sql`): the code is made
//! there and only its hash is stored, it expires after 7 days, a failed claim is
//! rate limited, and only the assigned physiotherapist may create or revoke.
//! This module only calls those functions and explains their answers.

use super::client::{ErrorKind, SbError, SupabaseClient};
use chrono::{DateTime, Utc};
use serde_json::{Value, json};
use std::fmt;

fn invalid(message: &str) -> SbError {
    SbError {
        kind: ErrorKind::Invalid,
        message: message.into(),
    }
}

/// The result of entering an invitation code.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ClaimStatus {
    /// The login is now linked to this patient record.
    Linked {
        patient_id: String,
    },
    /// Wrong, used, revoked or expired: the server never says which.
    Invalid,
    /// Too many wrong codes recently.
    Locked,
    AlreadyLinked,
    /// A physiotherapist account cannot claim an invitation.
    NotAllowed,
}

impl ClaimStatus {
    /// What to tell the person when the code did not link their account.
    pub fn message(&self) -> Option<&'static str> {
        match self {
            ClaimStatus::Linked { .. } => None,
            ClaimStatus::Invalid => {
                Some("That code did not work. Check it, or ask your physiotherapist for a new one.")
            }
            ClaimStatus::Locked => Some(
                "Too many wrong codes. Try again later (this can take up to a day), or ask your physiotherapist for a new code.",
            ),
            ClaimStatus::AlreadyLinked => {
                Some("Your account is already linked to a patient record.")
            }
            ClaimStatus::NotAllowed => {
                Some("A physiotherapist account cannot use an invitation code.")
            }
        }
    }
}

pub fn parse_claim(reply: &Value) -> Result<ClaimStatus, SbError> {
    match reply.get("status").and_then(Value::as_str) {
        Some("ok") => reply
            .get("patient_id")
            .and_then(Value::as_str)
            .map(|id| ClaimStatus::Linked {
                patient_id: id.to_string(),
            })
            .ok_or_else(|| invalid("The reply had no patient")),
        Some("invalid") => Ok(ClaimStatus::Invalid),
        Some("locked") => Ok(ClaimStatus::Locked),
        Some("already_linked") => Ok(ClaimStatus::AlreadyLinked),
        Some("not_allowed") => Ok(ClaimStatus::NotAllowed),
        _ => Err(invalid("Unexpected reply to the invitation code")),
    }
}

/// The code as the database expects it: 24 hex characters, dashes and spaces
/// ignored, any case. `None` when it cannot be a code, so a typing slip never
/// counts as a failed attempt against the limit.
pub fn normalize_code(input: &str) -> Option<String> {
    let code: String = input
        .chars()
        .filter(char::is_ascii_alphanumeric)
        .map(|c| c.to_ascii_uppercase())
        .collect();
    (code.len() == 24 && code.chars().all(|c| c.is_ascii_hexdigit())).then_some(code)
}

/// Enter an invitation code as the signed-in patient.
pub async fn claim(client: &SupabaseClient, input: &str) -> Result<ClaimStatus, SbError> {
    let Some(code) = normalize_code(input) else {
        // Not sent: it would only use up an attempt.
        return Ok(ClaimStatus::Invalid);
    };
    let reply = client
        .rpc("claim_patient_invite", &json!({ "p_token": code }))
        .await?;
    parse_claim(&reply)
}

/// A freshly made invitation. The code exists only here, once.
#[derive(Clone, PartialEq, Eq)]
pub struct NewInvite {
    pub patient_id: String,
    pub code: String,
    pub expires_at: DateTime<Utc>,
}

// The code is a credential: never in logs or panics.
impl fmt::Debug for NewInvite {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("NewInvite")
            .field("patient_id", &self.patient_id)
            .field("code", &"<hidden>")
            .field("expires_at", &self.expires_at)
            .finish()
    }
}

pub fn parse_new_invite(patient_id: &str, reply: &Value) -> Result<NewInvite, SbError> {
    let code = reply
        .get("token")
        .and_then(Value::as_str)
        .filter(|t| normalize_code(t).is_some())
        .ok_or_else(|| invalid("The invitation reply had no usable code"))?;
    let expires_at = reply
        .get("expires_at")
        .and_then(Value::as_str)
        .and_then(|t| t.parse().ok())
        .ok_or_else(|| invalid("The invitation reply had no expiry"))?;
    Ok(NewInvite {
        patient_id: patient_id.to_string(),
        code: code.to_string(),
        expires_at,
    })
}

/// Create an invitation for a patient record (replaces any older one).
pub async fn create(client: &SupabaseClient, patient_id: &str) -> Result<NewInvite, SbError> {
    let reply = client
        .rpc("create_patient_invite", &json!({ "p_patient": patient_id }))
        .await
        .map_err(|e| match e.kind {
            ErrorKind::Forbidden => SbError {
                kind: e.kind,
                message: "Only the assigned physiotherapist can invite this patient.".into(),
            },
            _ => e,
        })?;
    parse_new_invite(patient_id, &reply)
}

/// Revoke the active invitation. Returns how many were revoked.
pub async fn revoke(client: &SupabaseClient, patient_id: &str) -> Result<u32, SbError> {
    let reply = client
        .rpc("revoke_patient_invite", &json!({ "p_patient": patient_id }))
        .await?;
    reply
        .as_u64()
        .map(|n| n as u32)
        .ok_or_else(|| invalid("Unexpected reply to the revoke request"))
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum InviteStatus {
    Active,
    Expired,
    Claimed,
    Revoked,
}

impl InviteStatus {
    pub fn label(self) -> &'static str {
        match self {
            InviteStatus::Active => "Invitation active",
            InviteStatus::Expired => "Invitation expired",
            InviteStatus::Claimed => "Invitation used",
            InviteStatus::Revoked => "Invitation revoked",
        }
    }
}

/// What a physiotherapist may see of an invitation (never the code or its hash).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Invite {
    pub patient_id: String,
    pub stored_status: String,
    pub expires_at: DateTime<Utc>,
    pub created_at: Option<DateTime<Utc>>,
}

impl Invite {
    /// An active invitation past its end is expired, even before the database
    /// is asked to say so.
    pub fn status(&self, now: DateTime<Utc>) -> InviteStatus {
        match self.stored_status.as_str() {
            "claimed" => InviteStatus::Claimed,
            "revoked" => InviteStatus::Revoked,
            _ if self.expires_at <= now => InviteStatus::Expired,
            _ => InviteStatus::Active,
        }
    }
}

pub fn invite_from_row(row: &Value) -> Option<Invite> {
    let time = |k: &str| row.get(k)?.as_str()?.parse().ok();
    Some(Invite {
        patient_id: row.get("patient_id")?.as_str()?.to_string(),
        stored_status: row.get("status")?.as_str()?.to_string(),
        expires_at: time("expires_at")?,
        created_at: time("created_at"),
    })
}

/// The invitations the signed-in physiotherapist may see, newest first.
pub async fn pull_invites(client: &SupabaseClient) -> Result<Vec<Invite>, SbError> {
    Ok(client
        .select(
            "patient_invites",
            &[
                ("select", "patient_id,status,expires_at,created_at"),
                ("order", "created_at.desc"),
                ("limit", "200"),
            ],
        )
        .await?
        .iter()
        .filter_map(invite_from_row)
        .collect())
}

/// The newest invitation of a patient.
pub fn latest_for<'a>(invites: &'a [Invite], patient_id: &str) -> Option<&'a Invite> {
    invites
        .iter()
        .filter(|i| i.patient_id == patient_id)
        .max_by_key(|i| i.created_at)
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Duration;

    #[test]
    fn a_code_is_accepted_in_any_case_with_dashes_or_spaces_but_only_at_24_hex_characters() {
        let shown = "A1B2-C3D4-E5F6-0718-293A-4B5C";
        let plain = "A1B2C3D4E5F60718293A4B5C";
        assert_eq!(normalize_code(shown).as_deref(), Some(plain));
        assert_eq!(
            normalize_code(&shown.to_lowercase()).as_deref(),
            Some(plain)
        );
        assert_eq!(
            normalize_code(" a1b2 c3d4 e5f6 0718 293a 4b5c ").as_deref(),
            Some(plain)
        );
        for bad in [
            "",
            "A1B2-C3D4",
            "A1B2C3D4E5F60718293A4B5",
            "A1B2C3D4E5F60718293A4B5CD",
            "G1B2C3D4E5F60718293A4B5C",
            "A1B2C3D4E5F60718293A4B5!",
        ] {
            assert_eq!(normalize_code(bad), None, "{bad:?}");
        }
    }

    #[test]
    fn every_claim_status_is_understood_and_only_a_link_has_no_complaint() {
        let id = "10000000-0000-0000-0000-0000000000c1";
        assert_eq!(
            parse_claim(&json!({"status": "ok", "patient_id": id})),
            Ok(ClaimStatus::Linked {
                patient_id: id.into()
            })
        );
        for (status, want) in [
            ("invalid", ClaimStatus::Invalid),
            ("locked", ClaimStatus::Locked),
            ("already_linked", ClaimStatus::AlreadyLinked),
            ("not_allowed", ClaimStatus::NotAllowed),
        ] {
            let parsed = parse_claim(&json!({ "status": status })).unwrap();
            assert_eq!(parsed, want);
            assert!(parsed.message().is_some());
        }
        assert!(
            ClaimStatus::Linked {
                patient_id: id.into()
            }
            .message()
            .is_none()
        );
        assert!(parse_claim(&json!({"status": "ok"})).is_err());
        assert!(parse_claim(&json!({"status": "mystery"})).is_err());
        assert!(parse_claim(&json!(null)).is_err());
    }

    #[test]
    fn the_locked_message_matches_the_database_limits() {
        // The database locks for 15 minutes after 5 failures and for a day after 20.
        let text = ClaimStatus::Locked.message().unwrap();
        assert!(!text.contains("15 minutes"), "{text}");
        assert!(text.contains("later"));
    }

    #[test]
    fn the_invalid_message_never_says_why_a_code_failed() {
        let text = ClaimStatus::Invalid.message().unwrap().to_lowercase();
        for leak in ["expired", "used", "revoked"] {
            assert!(!text.contains(leak), "{leak}");
        }
    }

    #[test]
    fn a_new_invitation_needs_a_usable_code_and_an_expiry_and_hides_the_code_in_debug() {
        let reply = json!({"invite_id": "i", "token": "A1B2-C3D4-E5F6-0718-293A-4B5C",
                           "expires_at": "2026-12-08T10:00:00+00:00"});
        let invite = parse_new_invite("p1", &reply).unwrap();
        assert_eq!(invite.patient_id, "p1");
        assert_eq!(invite.code, "A1B2-C3D4-E5F6-0718-293A-4B5C");
        let shown = format!("{invite:?}");
        assert!(
            !shown.contains("A1B2") && shown.contains("hidden"),
            "{shown}"
        );
        assert!(
            parse_new_invite(
                "p1",
                &json!({"token": "short", "expires_at": "2026-12-08T10:00:00Z"})
            )
            .is_err()
        );
        assert!(
            parse_new_invite("p1", &json!({"token": "A1B2-C3D4-E5F6-0718-293A-4B5C"})).is_err()
        );
    }

    #[test]
    fn an_active_invitation_past_its_end_reads_as_expired() {
        let now = Utc::now();
        let invite = |status: &str, ends: DateTime<Utc>| Invite {
            patient_id: "p".into(),
            stored_status: status.into(),
            expires_at: ends,
            created_at: Some(now),
        };
        let later = now + Duration::days(3);
        let earlier = now - Duration::hours(1);
        assert_eq!(invite("active", later).status(now), InviteStatus::Active);
        assert_eq!(invite("active", earlier).status(now), InviteStatus::Expired);
        assert_eq!(
            invite("claimed", earlier).status(now),
            InviteStatus::Claimed
        );
        assert_eq!(invite("revoked", later).status(now), InviteStatus::Revoked);
    }

    #[test]
    fn rows_parse_and_the_newest_invitation_of_a_patient_wins() {
        let row = |patient: &str, status: &str, created: &str| {
            json!({"patient_id": patient, "status": status,
                   "expires_at": "2026-12-20T00:00:00Z", "created_at": created})
        };
        let invites: Vec<Invite> = [
            row("p1", "revoked", "2026-12-01T00:00:00Z"),
            row("p1", "active", "2026-12-02T00:00:00Z"),
            row("p2", "claimed", "2026-12-03T00:00:00Z"),
        ]
        .iter()
        .filter_map(invite_from_row)
        .collect();
        assert_eq!(invites.len(), 3);
        assert_eq!(latest_for(&invites, "p1").unwrap().stored_status, "active");
        assert!(latest_for(&invites, "nobody").is_none());
        assert!(invite_from_row(&json!({"patient_id": "p"})).is_none());
    }
}
