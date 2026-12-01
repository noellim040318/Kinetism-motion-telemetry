//! Physiotherapist actions: plan decisions, plan edits, messages, notifications.
//!
//! Whether an action is allowed is decided by the database policies, not here.
//! An update that no visible row accepts is reported as refused, never as saved.

use super::client::{ErrorKind, SbError, SupabaseClient};
use chrono::{DateTime, Utc};
use serde_json::{Value, json};
use std::collections::HashMap;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Decision {
    Approve,
    Reject,
    RequestChanges,
}

impl Decision {
    pub fn status_key(self) -> &'static str {
        match self {
            Decision::Approve => "approved",
            Decision::Reject => "rejected",
            Decision::RequestChanges => "changes_requested",
        }
    }

    /// A refusal or a change request must say why; the patient reads the note.
    pub fn needs_note(self) -> bool {
        !matches!(self, Decision::Approve)
    }
}

#[derive(Clone, Debug, PartialEq)]
pub enum Action {
    DecidePlan {
        plan_id: String,
        decision: Decision,
        notes: String,
        valid_until: Option<DateTime<Utc>>,
    },
    EditReps {
        item_id: String,
        reps: u32,
    },
    /// Turn the supervised-resistance variant on or off for one item of a
    /// pending plan. Only the physiotherapist can do this; the note is theirs.
    SetResistance {
        item_id: String,
        enabled: bool,
        note: String,
    },
    SendMessage {
        client_id: String,
        patient_id: String,
        recipient_id: String,
        body: String,
    },
    MarkNoticesRead(Vec<String>),
    /// The recipient marks messages as read.
    MarkMessagesRead(Vec<String>),
    /// Revoke the active invitation of a patient (assigned physiotherapist only).
    RevokeInvite {
        patient_id: String,
    },
    /// A physiotherapist registers a patient. The database assigns the
    /// physiotherapist to the patient; the patient's own login is linked later
    /// by the project administrator.
    CreatePatient {
        name: String,
        code: String,
        side: crate::clinical::Side,
        created_by: String,
    },
}

#[derive(Clone, Debug, PartialEq)]
pub struct Message {
    pub id: String,
    pub patient_id: String,
    pub sender_id: String,
    pub recipient_id: String,
    pub body: String,
    pub created_at: Option<DateTime<Utc>>,
    pub read: bool,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Notice {
    pub id: String,
    pub patient_id: Option<String>,
    pub kind: String,
    pub body: String,
    pub created_at: Option<DateTime<Utc>>,
    pub read: bool,
}

fn refused(message: &str) -> SbError {
    SbError {
        kind: ErrorKind::Forbidden,
        message: message.into(),
    }
}

fn invalid(message: &str) -> SbError {
    SbError {
        kind: ErrorKind::Invalid,
        message: message.into(),
    }
}

/// The row for a new patient. The database policy requires `created_by` to be
/// the signed-in physiotherapist and `user_id` to stay empty.
pub fn patient_insert_row(
    name: &str,
    code: &str,
    side: crate::clinical::Side,
    created_by: &str,
) -> Result<Value, SbError> {
    let (name, code) = (name.trim(), code.trim());
    if name.chars().count() < 2 {
        return Err(invalid("Enter the patient's name."));
    }
    if name.chars().count() > 200 {
        return Err(invalid("The name is limited to 200 characters."));
    }
    if code.is_empty() || code.chars().count() > 40 {
        return Err(invalid("The patient ID must be 1 to 40 characters."));
    }
    if created_by.is_empty() {
        return Err(invalid("You are not signed in."));
    }
    Ok(json!({
        "full_name": name,
        "patient_code": code,
        "affected_side": side.key(),
        "created_by": created_by,
    }))
}

/// Columns to write for the resistance variant. Turning it on needs the
/// physiotherapist's own description; turning it off restores the plain active
/// exercise. The app never suggests a load.
pub fn resistance_changes(enabled: bool, note: &str) -> Result<Value, SbError> {
    let note = note.trim();
    if !enabled {
        return Ok(json!({
            "assistance_mode": "active",
            "resistance_note": Value::Null,
            "caregiver_required": false,
        }));
    }
    if note.is_empty() {
        return Err(invalid(
            "Describe the resistance you will apply before turning this on.",
        ));
    }
    if note.chars().count() > 1000 {
        return Err(invalid(
            "The resistance note is limited to 1000 characters.",
        ));
    }
    Ok(json!({
        "assistance_mode": "supervised_resistance",
        "resistance_note": note,
        "caregiver_required": true,
    }))
}

#[cfg(test)]
mod resistance_tests {
    use super::*;

    #[test]
    fn a_new_patient_row_carries_the_creator_and_never_a_login() {
        use crate::clinical::Side;
        let row = patient_insert_row("  Siti Aminah ", " PT-204 ", Side::Left, "uid-1").unwrap();
        assert_eq!(row["full_name"], "Siti Aminah");
        assert_eq!(row["patient_code"], "PT-204");
        assert_eq!(row["affected_side"], "left");
        assert_eq!(row["created_by"], "uid-1");
        assert!(
            row.get("user_id").is_none(),
            "the login is linked by an admin"
        );
        for bad in [
            patient_insert_row("A", "PT-1", Side::Right, "uid"),
            patient_insert_row("Siti", "", Side::Right, "uid"),
            patient_insert_row("Siti", &"x".repeat(41), Side::Right, "uid"),
            patient_insert_row("Siti", "PT-1", Side::Right, ""),
        ] {
            assert!(bad.is_err());
        }
    }

    #[test]
    fn resistance_needs_the_physiotherapists_own_description() {
        assert!(resistance_changes(true, "  ").is_err());
        assert!(resistance_changes(true, &"x".repeat(1001)).is_err());
        let on = resistance_changes(true, " light manual resistance ").unwrap();
        assert_eq!(on["assistance_mode"], "supervised_resistance");
        assert_eq!(on["resistance_note"], "light manual resistance");
        assert_eq!(on["caregiver_required"], true);
    }

    #[test]
    fn turning_it_off_restores_the_plain_active_exercise() {
        let off = resistance_changes(false, "ignored").unwrap();
        assert_eq!(off["assistance_mode"], "active");
        assert!(off["resistance_note"].is_null());
    }
}

pub fn plan_changes(
    decision: Decision,
    notes: &str,
    valid_until: Option<DateTime<Utc>>,
) -> Result<Value, SbError> {
    let notes = notes.trim();
    if decision.needs_note() && notes.is_empty() {
        return Err(invalid("Write a note for the patient first."));
    }
    let mut changes = json!({
        "status": decision.status_key(),
        "decision_notes": (!notes.is_empty()).then_some(notes),
    });
    if decision == Decision::Approve
        && let Some(end) = valid_until
    {
        changes["valid_until"] = json!(end);
    }
    Ok(changes)
}

/// Run one action; the result is a short confirmation for the screen.
pub async fn run(client: &SupabaseClient, action: &Action) -> Result<String, SbError> {
    match action {
        Action::DecidePlan {
            plan_id,
            decision,
            notes,
            valid_until,
        } => {
            let changes = plan_changes(*decision, notes, *valid_until)?;
            let rows = client
                .update(
                    "exercise_plans",
                    &[("id", &format!("eq.{plan_id}")), ("status", "eq.pending")],
                    &changes,
                )
                .await?;
            if rows.is_empty() {
                return Err(refused(
                    "This plan could not be changed. It may already be decided, or it is not one of your patients.",
                ));
            }
            Ok(match decision {
                Decision::Approve => "Plan approved.",
                Decision::Reject => "Plan rejected.",
                Decision::RequestChanges => "Changes requested.",
            }
            .into())
        }
        Action::EditReps { item_id, reps } => {
            if !(1..=500).contains(reps) {
                return Err(invalid("Reps must be between 1 and 500."));
            }
            let rows = client
                .update(
                    "exercise_plan_items",
                    &[("id", &format!("eq.{item_id}"))],
                    &json!({"prescribed_reps": reps}),
                )
                .await?;
            if rows.is_empty() {
                return Err(refused(
                    "The item could not be changed. Only a pending plan can be edited.",
                ));
            }
            Ok("Reps updated.".into())
        }
        Action::SetResistance {
            item_id,
            enabled,
            note,
        } => {
            let changes = resistance_changes(*enabled, note)?;
            let rows = client
                .update(
                    "exercise_plan_items",
                    &[("id", &format!("eq.{item_id}"))],
                    &changes,
                )
                .await?;
            if rows.is_empty() {
                return Err(refused(
                    "The item could not be changed. Only a pending plan can be edited.",
                ));
            }
            Ok("Resistance variant updated.".into())
        }
        Action::SendMessage {
            client_id,
            patient_id,
            recipient_id,
            body,
        } => {
            let body = body.trim();
            if body.is_empty() {
                return Err(invalid("Write a message first."));
            }
            client
                .insert_once(
                    "messages",
                    &json!({"client_id": client_id, "patient_id": patient_id,
                            "recipient_id": recipient_id, "body": body}),
                )
                .await?;
            Ok("Message sent.".into())
        }
        Action::MarkNoticesRead(ids) => {
            if ids.is_empty() {
                return Ok(String::new());
            }
            client
                .update(
                    "notifications",
                    &[("id", &format!("in.({})", ids.join(",")))],
                    &json!({"read_at": Utc::now()}),
                )
                .await?;
            Ok(String::new())
        }
        Action::CreatePatient {
            name,
            code,
            side,
            created_by,
        } => {
            let row = patient_insert_row(name, code, *side, created_by)?;
            client.insert("patients", &row).await.map_err(|e| {
                if e.kind == ErrorKind::Conflict {
                    invalid("That patient ID is already used. Choose another.")
                } else {
                    e
                }
            })?;
            Ok("Patient created.".into())
        }
        Action::RevokeInvite { patient_id } => {
            let n = super::invites::revoke(client, patient_id).await?;
            Ok(if n == 0 {
                "There was no active invitation.".into()
            } else {
                "Invitation revoked.".into()
            })
        }
        Action::MarkMessagesRead(ids) => {
            if ids.is_empty() {
                return Ok(String::new());
            }
            client
                .update(
                    "messages",
                    &[("id", &format!("in.({})", ids.join(",")))],
                    &json!({"read_at": Utc::now()}),
                )
                .await?;
            Ok(String::new())
        }
    }
}

fn time(v: Option<&Value>) -> Option<DateTime<Utc>> {
    v?.as_str()?.parse().ok()
}

pub fn message_from_row(row: &Value) -> Option<Message> {
    Some(Message {
        id: row.get("id")?.as_str()?.to_string(),
        patient_id: row.get("patient_id")?.as_str()?.to_string(),
        sender_id: row.get("sender_id")?.as_str()?.to_string(),
        recipient_id: row.get("recipient_id")?.as_str()?.to_string(),
        body: row.get("body")?.as_str()?.to_string(),
        created_at: time(row.get("created_at")),
        read: row.get("read_at").is_some_and(|v| !v.is_null()),
    })
}

pub fn notice_from_row(row: &Value) -> Option<Notice> {
    Some(Notice {
        id: row.get("id")?.as_str()?.to_string(),
        patient_id: row
            .get("patient_id")
            .and_then(Value::as_str)
            .map(String::from),
        kind: row.get("type")?.as_str()?.to_string(),
        body: row
            .get("body")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string(),
        created_at: time(row.get("created_at")),
        read: row.get("read_at").is_some_and(|v| !v.is_null()),
    })
}

pub struct Extras {
    pub messages: Vec<Message>,
    pub notices: Vec<Notice>,
    /// Patient record id to the patient's login (profile) id, for messages.
    pub logins: HashMap<String, String>,
    /// Patient record id to the assigned physiotherapist's profile id: who a
    /// patient's messages go to.
    pub physios: HashMap<String, String>,
    /// Invitations of the patients this physiotherapist looks after.
    pub invites: Vec<super::invites::Invite>,
}

pub async fn pull_extras(client: &SupabaseClient) -> Result<Extras, SbError> {
    let messages = client
        .select(
            "messages",
            &[
                ("select", "*"),
                ("order", "created_at.desc"),
                ("limit", "200"),
            ],
        )
        .await?
        .iter()
        .filter_map(message_from_row)
        .collect();
    let notices = client
        .select(
            "notifications",
            &[
                ("select", "*"),
                ("order", "created_at.desc"),
                ("limit", "100"),
            ],
        )
        .await?
        .iter()
        .filter_map(notice_from_row)
        .collect();
    let logins = client
        .select("patients", &[("select", "id,user_id")])
        .await?
        .iter()
        .filter_map(|r| {
            Some((
                r.get("id")?.as_str()?.to_string(),
                r.get("user_id")?.as_str()?.to_string(),
            ))
        })
        .collect();
    let physios = client
        .select(
            "physio_patient_assignments",
            &[("select", "patient_id,physio_id"), ("active", "eq.true")],
        )
        .await?
        .iter()
        .filter_map(|r| {
            Some((
                r.get("patient_id")?.as_str()?.to_string(),
                r.get("physio_id")?.as_str()?.to_string(),
            ))
        })
        .collect();
    // Optional: before the invitation migration is applied this table does not
    // exist, and that must not hide messages or notices.
    let invites = super::invites::pull_invites(client)
        .await
        .unwrap_or_default();
    Ok(Extras {
        messages,
        notices,
        logins,
        physios,
        invites,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_refusal_or_change_request_needs_a_note_but_an_approval_does_not() {
        assert!(plan_changes(Decision::Approve, "", None).is_ok());
        for d in [Decision::Reject, Decision::RequestChanges] {
            assert!(plan_changes(d, "   ", None).is_err(), "{d:?}");
            assert!(plan_changes(d, "fewer reps", None).is_ok());
        }
    }

    #[test]
    fn a_decision_changes_only_status_notes_and_the_approval_window() {
        let end: DateTime<Utc> = "2027-01-01T00:00:00Z".parse().unwrap();
        let approve = plan_changes(Decision::Approve, " ok ", Some(end)).unwrap();
        assert_eq!(approve["status"], "approved");
        assert_eq!(approve["decision_notes"], "ok");
        assert!(approve.get("valid_until").is_some());
        let reject = plan_changes(Decision::Reject, "no", Some(end)).unwrap();
        assert!(
            reject.get("valid_until").is_none(),
            "only an approval has a window"
        );
        let keys: Vec<_> = approve.as_object().unwrap().keys().collect();
        assert!(!keys.iter().any(|k| *k == "decided_by" || *k == "version"));
    }

    #[test]
    fn rows_that_cannot_be_read_are_skipped() {
        assert!(message_from_row(&json!({"id": "m"})).is_none());
        let n = notice_from_row(&json!({
            "id": "n", "type": "plan_pending", "body": "A plan needs review",
            "read_at": null, "patient_id": null
        }))
        .unwrap();
        assert!(!n.read && n.patient_id.is_none());
    }
}
