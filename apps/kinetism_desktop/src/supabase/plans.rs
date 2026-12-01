//! Exercise plans. A plan is only a proposal until a physiotherapist approves it;
//! the database refuses to save game sessions against anything else.

use super::client::{SbError, SupabaseClient};
use crate::grading::SuggestedItem;
use chrono::{DateTime, Utc};
use serde_json::{Value, json};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PlanStatus {
    Pending,
    Approved,
    Rejected,
    ChangesRequested,
    Expired,
}

impl PlanStatus {
    pub fn from_key(key: &str) -> Option<PlanStatus> {
        match key {
            "pending" => Some(PlanStatus::Pending),
            "approved" => Some(PlanStatus::Approved),
            "rejected" => Some(PlanStatus::Rejected),
            "changes_requested" => Some(PlanStatus::ChangesRequested),
            "expired" => Some(PlanStatus::Expired),
            _ => None,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            PlanStatus::Pending => "PENDING",
            PlanStatus::Approved => "APPROVED",
            PlanStatus::Rejected => "REJECTED",
            PlanStatus::ChangesRequested => "CHANGES REQUESTED",
            PlanStatus::Expired => "EXPIRED",
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct PlanItem {
    pub id: String,
    pub exercise_key: String,
    pub exercise_level: u8,
    pub assistance_mode: String,
    pub reps: Option<u32>,
    pub caregiver_required: bool,
    pub caregiver_instructions: String,
    /// The physiotherapist's own description of any resistance they apply.
    /// The app never sets or measures resistance.
    pub resistance_note: String,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Plan {
    pub id: String,
    pub patient_id: String,
    pub version: u32,
    pub status: PlanStatus,
    pub rationale: String,
    pub decision_notes: String,
    pub decided_at: Option<DateTime<Utc>>,
    pub valid_until: Option<DateTime<Utc>>,
    pub created_at: Option<DateTime<Utc>>,
    pub items: Vec<PlanItem>,
}

impl Plan {
    /// The status to show: an approved plan past its end date is expired even
    /// before the server has marked it.
    pub fn effective_status(&self, now: DateTime<Utc>) -> PlanStatus {
        match (self.status, self.valid_until) {
            (PlanStatus::Approved, Some(end)) if end <= now => PlanStatus::Expired,
            (status, _) => status,
        }
    }

    pub fn is_playable(&self, now: DateTime<Utc>) -> bool {
        self.effective_status(now) == PlanStatus::Approved
    }
}

fn time(v: Option<&Value>) -> Option<DateTime<Utc>> {
    v?.as_str()?.parse().ok()
}

fn text(row: &Value, key: &str) -> String {
    row.get(key)
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string()
}

pub fn item_from_row(row: &Value) -> Option<PlanItem> {
    Some(PlanItem {
        id: row.get("id")?.as_str()?.to_string(),
        exercise_key: row.get("exercise_key")?.as_str()?.to_string(),
        exercise_level: row.get("exercise_level")?.as_u64()?.min(4) as u8,
        assistance_mode: row.get("assistance_mode")?.as_str()?.to_string(),
        reps: row
            .get("prescribed_reps")
            .and_then(Value::as_u64)
            .map(|r| r as u32),
        caregiver_required: row
            .get("caregiver_required")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        caregiver_instructions: text(row, "caregiver_instructions"),
        resistance_note: text(row, "resistance_note"),
    })
}

/// `exercise_plan_items` rows come embedded in the plan row.
pub fn plan_from_row(row: &Value) -> Option<Plan> {
    let items = row
        .get("exercise_plan_items")
        .and_then(Value::as_array)
        .map(|rows| rows.iter().filter_map(item_from_row).collect())
        .unwrap_or_default();
    Some(Plan {
        id: row.get("id")?.as_str()?.to_string(),
        patient_id: row.get("patient_id")?.as_str()?.to_string(),
        version: row.get("version")?.as_u64()? as u32,
        status: PlanStatus::from_key(row.get("status")?.as_str()?)?,
        rationale: text(row, "rationale"),
        decision_notes: text(row, "decision_notes"),
        decided_at: time(row.get("decided_at")),
        valid_until: time(row.get("valid_until")),
        created_at: time(row.get("created_at")),
        items,
    })
}

pub fn item_row(plan_id: &str, item: &SuggestedItem) -> Value {
    json!({
        "plan_id": plan_id,
        "exercise_key": item.exercise_key,
        "exercise_level": item.exercise_level.clamp(1, 4),
        "assistance_mode": item.assistance_mode,
        "prescribed_reps": item.reps,
        "caregiver_required": item.caregiver_required,
        "caregiver_instructions": (!item.caregiver_instructions.is_empty())
            .then_some(item.caregiver_instructions),
    })
}

pub async fn pull_plans(client: &SupabaseClient) -> Result<Vec<Plan>, SbError> {
    Ok(client
        .select(
            "exercise_plans",
            &[
                ("select", "*,exercise_plan_items(*)"),
                ("order", "created_at.desc"),
            ],
        )
        .await?
        .iter()
        .filter_map(plan_from_row)
        // A plan whose items did not upload cannot be approved: not shown.
        .filter(|p| !p.items.is_empty())
        .collect())
}

/// Propose a plan. It starts as pending; the server sets the version and who
/// proposed it. Needs a connection (the plan id comes from the server).
pub async fn propose(
    client: &SupabaseClient,
    patient_id: &str,
    rationale: &str,
    items: &[SuggestedItem],
) -> Result<(), SbError> {
    let plan = client
        .insert(
            "exercise_plans",
            &json!({"patient_id": patient_id, "rationale": rationale}),
        )
        .await?;
    let plan_id = plan
        .first()
        .and_then(|p| p.get("id"))
        .and_then(Value::as_str)
        .ok_or_else(|| SbError {
            kind: super::client::ErrorKind::Invalid,
            message: "The plan was not saved".into(),
        })?
        .to_string();
    let rows: Vec<Value> = items.iter().map(|i| item_row(&plan_id, i)).collect();
    client
        .insert("exercise_plan_items", &Value::Array(rows))
        .await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::grading::suggest_items;

    fn plan(status: PlanStatus, until: Option<&str>) -> Plan {
        Plan {
            id: "p".into(),
            patient_id: "x".into(),
            version: 1,
            status,
            rationale: String::new(),
            decision_notes: String::new(),
            decided_at: None,
            valid_until: until.map(|u| u.parse().unwrap()),
            created_at: None,
            items: vec![],
        }
    }

    #[test]
    fn only_a_current_approved_plan_can_be_played() {
        let now: DateTime<Utc> = "2026-12-01T00:00:00Z".parse().unwrap();
        assert!(plan(PlanStatus::Approved, None).is_playable(now));
        assert!(plan(PlanStatus::Approved, Some("2027-01-01T00:00:00Z")).is_playable(now));
        let lapsed = plan(PlanStatus::Approved, Some("2026-11-30T00:00:00Z"));
        assert_eq!(lapsed.effective_status(now), PlanStatus::Expired);
        for s in [
            PlanStatus::Pending,
            PlanStatus::Rejected,
            PlanStatus::ChangesRequested,
            PlanStatus::Expired,
        ] {
            assert!(!plan(s, None).is_playable(now), "{s:?}");
        }
    }

    #[test]
    fn a_plan_row_with_embedded_items_is_read() {
        let row = json!({
            "id": "p1", "patient_id": "x", "version": 2, "status": "changes_requested",
            "decision_notes": "fewer reps", "created_at": "2026-11-30T10:00:00Z",
            "exercise_plan_items": [{
                "id": "i1", "exercise_key": "pnf_d1", "exercise_level": 1,
                "assistance_mode": "passive", "prescribed_reps": 8, "caregiver_required": true
            }, {"id": "broken"}]
        });
        let p = plan_from_row(&row).unwrap();
        assert_eq!((p.version, p.status), (2, PlanStatus::ChangesRequested));
        assert_eq!(p.items.len(), 1, "an unreadable item is skipped");
        assert_eq!(p.items[0].reps, Some(8));
        assert!(plan_from_row(&json!({"id": "p", "status": "mystery"})).is_none());
    }

    #[test]
    fn a_proposed_item_carries_no_load_and_keeps_the_caregiver_rule() {
        for level in 1..=4 {
            for item in suggest_items(level) {
                let row = item_row("plan", &item);
                assert_ne!(row["assistance_mode"], "supervised_resistance");
                assert!(row.get("resistance_note").is_none());
                if row["assistance_mode"] == "passive" {
                    assert_eq!(row["caregiver_required"], true);
                }
            }
        }
    }
}
