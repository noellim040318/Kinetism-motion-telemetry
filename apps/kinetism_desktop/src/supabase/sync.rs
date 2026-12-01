//! Mapping between the app's records and the Supabase tables, plus the
//! push (idempotent) and pull calls the sync worker makes.
//!
//! The app's `MeasurementRecord` is split over two tables: the provisional or
//! confirmed grade goes to `mmt_assessments`, the measured angles to
//! `movement_measurements`. Both rows use the record id as `client_id`, so a
//! retried upload never duplicates. Only a physiotherapist confirmation sets
//! the clinical grade; the automatic estimate is always stored as provisional.

use super::client::{ErrorKind, SbError, SupabaseClient};
use crate::clinical::{Anthropometrics, Movement, Side, mmt_title};
use crate::grading::{GradeModifier, allows_modifier};
use crate::model::{GameLevel, GameSession, MeasurementRecord, MmtSource, Patient, SOURCE_DESKTOP};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

/// Stored with every assessment so a later grader can be told apart.
pub fn grading_version() -> &'static str {
    use crate::grading::Grader;
    crate::grading::RuleBasedGrader.version()
}
pub const TORQUE_METHOD: &str = "arm-model-estimate";

/// One queued upload. Persisted by the store so it survives a restart.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub enum SyncItem {
    Record(MeasurementRecord),
    Patient(Patient),
    Game(Box<GameSession>),
}

impl SyncItem {
    pub fn id(&self) -> &str {
        match self {
            SyncItem::Record(r) => &r.id,
            SyncItem::Patient(p) => &p.id,
            SyncItem::Game(g) => &g.id,
        }
    }
}

fn invalid(message: impl Into<String>) -> SbError {
    SbError {
        kind: ErrorKind::Invalid,
        message: message.into(),
    }
}

/// Supabase patient ids are UUIDs. A record for a patient that only exists
/// locally cannot be uploaded and must be reported, not guessed.
fn require_uuid(id: &str) -> Result<(), SbError> {
    uuid::Uuid::parse_str(id).map(|_| ()).map_err(|_| {
        invalid("This patient is not in Supabase yet, so the record stays on this computer")
    })
}

pub fn assessment_row(r: &MeasurementRecord) -> Value {
    use crate::grading::Grader;
    json!({
        "client_id": r.id,
        "patient_id": r.patient_id,
        "side": r.side.map(Side::key),
        "movement": r.movement.key(),
        "assessed_at": r.recorded_at,
        // The automatic estimate, whoever confirmed it later.
        "provisional_grade": r.auto_mmt_grade.unwrap_or(r.mmt_grade),
        "grading_method": crate::grading::RuleBasedGrader.name(),
        "grading_version": grading_version(),
    })
}

pub fn measurement_row(r: &MeasurementRecord, assessment_id: Option<&str>) -> Value {
    json!({
        "client_id": r.id,
        "patient_id": r.patient_id,
        "assessment_id": assessment_id,
        "movement": r.movement.key(),
        "side": r.side.map(Side::key),
        "peak_angle_deg": r.peak_angle_degrees.unwrap_or(r.angle_degrees),
        "data_source": "live",
        "torque_estimate_nm": r.torque_nm,
        "torque_method": r.torque_nm.map(|_| TORQUE_METHOD),
        "recorded_at": r.recorded_at,
    })
}

/// A record whose grade a physiotherapist set is pushed as a confirmation.
pub fn is_confirmed(r: &MeasurementRecord) -> bool {
    r.mmt_source == MmtSource::Physio
}

pub fn patient_changes(p: &Patient) -> Value {
    json!({
        "full_name": p.name,
        "affected_side": p.affected_side.map(Side::key),
        "bicep_circumference_cm": p.arm.map(|a| a.bicep_cm),
        "forearm_circumference_cm": p.arm.map(|a| a.forearm_cm),
        "arm_length_cm": p.arm.map(|a| a.arm_length_cm),
    })
}

pub fn patient_from_row(row: &Value) -> Option<Patient> {
    let num = |k: &str| {
        row.get(k).and_then(|v| {
            v.as_f64()
                .or_else(|| v.as_str().and_then(|s| s.parse().ok()))
        })
    };
    let arm = match (
        num("bicep_circumference_cm"),
        num("forearm_circumference_cm"),
        num("arm_length_cm"),
    ) {
        (Some(bicep_cm), Some(forearm_cm), Some(arm_length_cm)) => Some(Anthropometrics {
            bicep_cm,
            forearm_cm,
            arm_length_cm,
        }),
        _ => None,
    };
    Some(Patient {
        id: row.get("id")?.as_str()?.to_string(),
        name: row.get("full_name")?.as_str()?.to_string(),
        code: row.get("patient_code")?.as_str()?.to_string(),
        arm,
        affected_side: row
            .get("affected_side")
            .and_then(Value::as_str)
            .and_then(Side::from_key),
        updated_at: time(row.get("updated_at")),
    })
}

fn time(v: Option<&Value>) -> Option<DateTime<Utc>> {
    v?.as_str()?.parse().ok()
}

fn movement_from_key(key: &str) -> Option<Movement> {
    Movement::ALL.into_iter().find(|m| m.key() == key)
}

/// Rebuild a record from a `movement_measurements` row with its embedded
/// `mmt_assessments` row. Fields Supabase does not store stay empty or zero.
pub fn record_from_row(row: &Value) -> Option<MeasurementRecord> {
    let movement = movement_from_key(row.get("movement")?.as_str()?)?;
    let side = row
        .get("side")
        .and_then(Value::as_str)
        .and_then(Side::from_key);
    let assessment = row.get("mmt_assessments").filter(|a| a.is_object());
    let confirmed = assessment
        .and_then(|a| a.get("status"))
        .and_then(Value::as_str)
        == Some("confirmed");
    let grade_of = |key: &str| {
        assessment
            .and_then(|a| a.get(key))
            .and_then(Value::as_u64)
            .map(|g| g.min(5) as u8)
    };
    let auto = grade_of("provisional_grade");
    let grade = if confirmed {
        grade_of("clinical_grade")?
    } else {
        auto?
    };
    let num = |k: &str| {
        row.get(k).and_then(|v| {
            v.as_f64()
                .or_else(|| v.as_str().and_then(|s| s.parse().ok()))
        })
    };
    let peak = num("peak_angle_deg")?;
    Some(MeasurementRecord {
        id: row.get("client_id")?.as_str()?.to_string(),
        patient_id: row.get("patient_id")?.as_str()?.to_string(),
        patient_name: String::new(),
        body_part: movement.body_part().into(),
        movement,
        side,
        arm: Anthropometrics::default(),
        angle_degrees: peak,
        peak_angle_degrees: Some(peak),
        force_newtons: 0.0,
        torque_nm: num("torque_estimate_nm"),
        mmt_grade: grade,
        mmt_title: mmt_title(grade).into(),
        mmt_rationale: if confirmed {
            "Confirmed by a physiotherapist.".into()
        } else {
            "Provisional automatic estimate (rule-based, not clinically validated).".into()
        },
        mmt_source: if confirmed {
            MmtSource::Physio
        } else {
            MmtSource::Auto
        },
        auto_mmt_grade: auto,
        mmt_modifier: if confirmed {
            assessment
                .and_then(|a| a.get("clinical_modifier"))
                .and_then(Value::as_str)
                .and_then(GradeModifier::from_key)
                .filter(|_| allows_modifier(grade))
        } else {
            None
        },
        attempt_number: 0,
        elbow_flexion_degrees: None,
        plane_degrees: None,
        recorded_at: time(row.get("recorded_at")),
        source: SOURCE_DESKTOP.into(),
    })
}

/// Upload one item. Every step is safe to repeat.
pub async fn push(client: &SupabaseClient, item: &SyncItem) -> Result<(), SbError> {
    match item {
        SyncItem::Patient(p) => {
            require_uuid(&p.id)?;
            let rows = client
                .update(
                    "patients",
                    &[("id", &format!("eq.{}", p.id))],
                    &patient_changes(p),
                )
                .await?;
            if rows.is_empty() {
                return Err(SbError {
                    kind: ErrorKind::Forbidden,
                    message: "You are not allowed to change this patient".into(),
                });
            }
            Ok(())
        }
        SyncItem::Record(r) => push_record(client, r).await,
        SyncItem::Game(g) => push_game(client, g).await,
    }
}

/// The exercise a level stands for in a plan. The 2D apple level is not a
/// plan exercise, so it can never be uploaded.
pub fn exercise_key(level: GameLevel) -> Option<&'static str> {
    match level {
        GameLevel::AppleTrace => None,
        _ => Some(level.key()),
    }
}

pub fn game_row(g: &GameSession) -> Result<Value, SbError> {
    let item = g.plan_item_id.as_deref().ok_or_else(|| {
        invalid("This round was not played from an approved plan, so it stays on this computer")
    })?;
    require_uuid(item)?;
    let key =
        exercise_key(g.level).ok_or_else(|| invalid("This game is not part of exercise plans"))?;
    let mode = g
        .assistance_mode
        .as_deref()
        .ok_or_else(|| invalid("The round has no assistance mode"))?;
    Ok(json!({
        "client_id": g.id,
        "patient_id": g.patient_id,
        "plan_item_id": item,
        "game_name": g.level.title(),
        "exercise_key": key,
        "assistance_mode": mode,
        "reps": g.reps,
        "clean_reps": g.clean_reps,
        "duration_s": g.duration_seconds,
        "max_angle_deg": g.max_elevation_deg,
        // Path accuracy only. Forearm rotation is scored separately and is not
        // measured by every round, so it is left empty rather than invented.
        "spatial_score": g.accuracy_percent.clamp(0.0, 100.0),
        "game_score": g.score_percent.clamp(0.0, 100.0),
        "data_source": "live",
        "recorded_at": g.recorded_at,
        "results": {
            "side": g.side.key(), "level_index": g.level.index(), "points": g.points,
            "stars": g.stars, "bombs_hit": g.bombs_hit, "max_combo": g.max_combo,
            "completion_percent": g.completion_percent,
        },
    }))
}

pub fn game_from_row(row: &Value) -> Option<GameSession> {
    let results = row.get("results").filter(|r| r.is_object());
    let int = |k: &str| {
        results
            .and_then(|r| r.get(k))
            .and_then(Value::as_i64)
            .unwrap_or(0)
    };
    let num = |v: Option<&Value>| {
        v.and_then(|v| {
            v.as_f64()
                .or_else(|| v.as_str().and_then(|s| s.parse().ok()))
        })
    };
    let key = row.get("exercise_key")?.as_str()?;
    let level = GameLevel::from_key(key).filter(|l| exercise_key(*l).is_some())?;
    let side = results
        .and_then(|r| r.get("side"))
        .and_then(Value::as_str)
        .and_then(Side::from_key)
        .unwrap_or_default();
    Some(GameSession {
        id: row.get("client_id")?.as_str()?.to_string(),
        patient_id: row.get("patient_id")?.as_str()?.to_string(),
        patient_name: String::new(),
        side,
        level,
        score_percent: num(row.get("game_score")).unwrap_or(0.0),
        points: int("points"),
        stars: int("stars").clamp(0, 3) as u8,
        reps: row.get("reps").and_then(Value::as_u64).unwrap_or(0) as u32,
        clean_reps: row.get("clean_reps").and_then(Value::as_u64).unwrap_or(0) as u32,
        bombs_hit: int("bombs_hit").max(0) as u32,
        max_combo: int("max_combo").max(0) as u32,
        accuracy_percent: num(row.get("spatial_score")).unwrap_or(0.0),
        completion_percent: results
            .and_then(|r| num(r.get("completion_percent")))
            .unwrap_or(0.0),
        duration_seconds: num(row.get("duration_s")).unwrap_or(0.0),
        max_elevation_deg: num(row.get("max_angle_deg")).unwrap_or(0.0),
        recorded_at: time(row.get("recorded_at")),
        source: SOURCE_DESKTOP.into(),
        plan_item_id: row
            .get("plan_item_id")
            .and_then(Value::as_str)
            .map(String::from),
        assistance_mode: row
            .get("assistance_mode")
            .and_then(Value::as_str)
            .map(String::from),
    })
}

async fn push_game(client: &SupabaseClient, g: &GameSession) -> Result<(), SbError> {
    require_uuid(&g.patient_id)?;
    // The database accepts it only against a currently approved plan item.
    client.insert_once("game_sessions", &game_row(g)?).await?;
    Ok(())
}

pub async fn pull_games(client: &SupabaseClient) -> Result<Vec<GameSession>, SbError> {
    Ok(client
        .select(
            "game_sessions",
            &[("select", "*"), ("order", "recorded_at.desc")],
        )
        .await?
        .iter()
        .filter_map(game_from_row)
        .collect())
}

async fn push_record(client: &SupabaseClient, r: &MeasurementRecord) -> Result<(), SbError> {
    require_uuid(&r.patient_id)?;
    if r.side.is_none() {
        return Err(invalid("The record has no side, so it cannot be uploaded"));
    }
    client
        .insert_once("mmt_assessments", &assessment_row(r))
        .await?;
    let filter = [("client_id", format!("eq.{}", r.id))];
    let query: Vec<(&str, &str)> = filter.iter().map(|(k, v)| (*k, v.as_str())).collect();
    let existing = client.select("mmt_assessments", &query).await?;
    let assessment = existing
        .first()
        .ok_or_else(|| invalid("The assessment was not saved"))?;
    let assessment_id = assessment.get("id").and_then(Value::as_str);
    client
        .insert_once("movement_measurements", &measurement_row(r, assessment_id))
        .await?;
    let already = assessment.get("status").and_then(Value::as_str) == Some("confirmed");
    if is_confirmed(r) && !already {
        let rows = client
            .update(
                "mmt_assessments",
                &query,
                &json!({
                    "status": "confirmed",
                    "clinical_grade": r.mmt_grade,
                    "clinical_modifier": r
                        .mmt_modifier
                        .filter(|_| allows_modifier(r.mmt_grade))
                        .map(GradeModifier::key),
                }),
            )
            .await?;
        if rows.is_empty() {
            return Err(SbError {
                kind: ErrorKind::Forbidden,
                message: "Only the assigned physiotherapist can confirm a grade".into(),
            });
        }
    }
    Ok(())
}

pub async fn pull(
    client: &SupabaseClient,
) -> Result<(Vec<Patient>, Vec<MeasurementRecord>), SbError> {
    let patients = client
        .select("patients", &[("select", "*")])
        .await?
        .iter()
        .filter_map(patient_from_row)
        .collect();
    let records = client
        .select(
            "movement_measurements",
            &[
                ("select", "*,mmt_assessments(*)"),
                ("order", "recorded_at.desc"),
            ],
        )
        .await?
        .iter()
        .filter_map(record_from_row)
        .collect();
    Ok((patients, records))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn record(source: MmtSource, grade: u8, auto: u8) -> MeasurementRecord {
        MeasurementRecord {
            id: "rec-1-abcd".into(),
            patient_id: "10000000-0000-0000-0000-0000000000a1".into(),
            patient_name: "A".into(),
            body_part: "Shoulder".into(),
            movement: Movement::ShoulderAbduction,
            side: Some(Side::Right),
            arm: Anthropometrics::default(),
            angle_degrees: 40.0,
            peak_angle_degrees: Some(42.0),
            force_newtons: 0.0,
            torque_nm: Some(3.5),
            mmt_grade: grade,
            mmt_title: mmt_title(grade).into(),
            mmt_rationale: String::new(),
            mmt_source: source,
            auto_mmt_grade: Some(auto),
            mmt_modifier: None,
            attempt_number: 1,
            elbow_flexion_degrees: None,
            plane_degrees: None,
            recorded_at: None,
            source: SOURCE_DESKTOP.into(),
        }
    }

    #[test]
    fn the_reach_games_upload_under_their_own_exercise_keys_and_come_back() {
        for (level, key) in [
            (GameLevel::Tabletop, "tabletop_slide"),
            (GameLevel::Supine, "supine_lift"),
        ] {
            let row = game_row(&session(Some(ITEM), level)).unwrap();
            assert_eq!(row["exercise_key"], key);
            assert_eq!(game_from_row(&row).unwrap().level, level);
        }
        assert!(game_row(&session(Some(ITEM), GameLevel::AppleTrace)).is_err());
    }

    #[test]
    fn the_automatic_estimate_is_stored_as_provisional_even_after_a_physio_override() {
        let r = record(MmtSource::Physio, 4, 2);
        let row = assessment_row(&r);
        assert_eq!(row["provisional_grade"], 2);
        assert!(row.get("clinical_grade").is_none(), "never sent on insert");
        assert!(row.get("status").is_none());
        assert!(is_confirmed(&r));
        assert!(!is_confirmed(&record(MmtSource::Auto, 2, 2)));
    }

    #[test]
    fn a_torque_estimate_always_names_its_method() {
        let row = measurement_row(&record(MmtSource::Auto, 2, 2), Some("x"));
        assert_eq!(row["torque_method"], TORQUE_METHOD);
        let mut r = record(MmtSource::Auto, 2, 2);
        r.torque_nm = None;
        assert!(measurement_row(&r, None)["torque_method"].is_null());
    }

    #[test]
    fn a_local_only_patient_is_refused_not_uploaded() {
        assert!(require_uuid("patient-1700000-abcd").is_err());
        assert!(require_uuid("10000000-0000-0000-0000-0000000000a1").is_ok());
    }

    #[test]
    fn a_confirmed_assessment_wins_and_keeps_the_provisional_estimate() {
        let row = json!({
            "client_id": "rec-1", "patient_id": "p", "movement": "elbow_flexion",
            "side": "left", "peak_angle_deg": "88.50", "torque_estimate_nm": null,
            "recorded_at": "2026-11-30T10:00:00Z",
            "mmt_assessments": {"status": "confirmed", "provisional_grade": 2, "clinical_grade": 4}
        });
        let r = record_from_row(&row).unwrap();
        assert_eq!((r.mmt_grade, r.auto_mmt_grade), (4, Some(2)));
        assert_eq!(r.mmt_source, MmtSource::Physio);
        assert_eq!(r.peak_angle_degrees, Some(88.5));
    }

    #[test]
    fn a_provisional_assessment_stays_automatic() {
        let row = json!({
            "client_id": "rec-2", "patient_id": "p", "movement": "shoulder_abduction",
            "side": "right", "peak_angle_deg": 30,
            "mmt_assessments": {"status": "provisional", "provisional_grade": 1, "clinical_grade": null}
        });
        let r = record_from_row(&row).unwrap();
        assert_eq!((r.mmt_grade, r.mmt_source), (1, MmtSource::Auto));
    }

    #[test]
    fn rows_that_cannot_be_read_are_skipped_not_invented() {
        assert!(record_from_row(&json!({"client_id": "x", "movement": "knee"})).is_none());
        assert!(
            record_from_row(&json!({"client_id": "x", "patient_id": "p",
                "movement": "elbow_flexion", "peak_angle_deg": 5, "mmt_assessments": null}))
            .is_none(),
            "no assessment means no grade"
        );
    }

    #[test]
    fn a_patient_row_maps_with_and_without_arm_measurements() {
        let full = json!({"id": "i", "full_name": "A", "patient_code": "PT-A",
            "affected_side": "left", "bicep_circumference_cm": "30.5",
            "forearm_circumference_cm": 25, "arm_length_cm": 56.0,
            "updated_at": "2026-11-30T10:00:00Z"});
        let p = patient_from_row(&full).unwrap();
        assert_eq!(p.arm.unwrap().bicep_cm, 30.5);
        assert_eq!(p.affected_side, Some(Side::Left));
        let bare = json!({"id": "i", "full_name": "A", "patient_code": "PT-A"});
        assert!(patient_from_row(&bare).unwrap().arm.is_none());
    }

    fn session(plan_item: Option<&str>, level: GameLevel) -> GameSession {
        GameSession {
            id: "game-1-abcd".into(),
            patient_id: "10000000-0000-0000-0000-0000000000a1".into(),
            patient_name: "A".into(),
            side: Side::Left,
            level,
            score_percent: 82.5,
            points: 640,
            stars: 2,
            reps: 8,
            clean_reps: 6,
            bombs_hit: 1,
            max_combo: 4,
            accuracy_percent: 77.0,
            completion_percent: 100.0,
            duration_seconds: 61.5,
            max_elevation_deg: 120.0,
            recorded_at: None,
            source: SOURCE_DESKTOP.into(),
            plan_item_id: plan_item.map(String::from),
            assistance_mode: plan_item.map(|_| "active".into()),
        }
    }

    const ITEM: &str = "30000000-0000-0000-0000-0000000000a1";

    #[test]
    fn a_round_without_an_approved_plan_item_is_never_uploaded() {
        assert!(game_row(&session(None, GameLevel::PnfD1)).is_err());
        assert!(game_row(&session(Some("not-a-uuid"), GameLevel::PnfD1)).is_err());
        assert!(game_row(&session(Some(ITEM), GameLevel::AppleTrace)).is_err());
    }

    #[test]
    fn a_session_row_names_the_exercise_and_does_not_invent_a_rotation_score() {
        let row = game_row(&session(Some(ITEM), GameLevel::PnfD2)).unwrap();
        assert_eq!(row["exercise_key"], "pnf_d2");
        assert_eq!(row["assistance_mode"], "active");
        assert_eq!(row["data_source"], "live");
        assert_eq!(row["spatial_score"], 77.0);
        assert!(row.get("rotation_score").is_none());
    }

    #[test]
    fn a_session_survives_the_round_trip_through_a_row() {
        let sent = session(Some(ITEM), GameLevel::PnfD1);
        let mut row = game_row(&sent).unwrap();
        row["recorded_at"] = json!("2026-11-30T10:00:00Z");
        let back = game_from_row(&row).unwrap();
        assert_eq!(back.level, GameLevel::PnfD1);
        assert_eq!(
            (back.points, back.stars, back.reps, back.clean_reps),
            (640, 2, 8, 6)
        );
        assert_eq!(
            (back.bombs_hit, back.max_combo, back.side),
            (1, 4, Side::Left)
        );
        assert_eq!(back.score_percent, 82.5);
        assert_eq!(back.plan_item_id.as_deref(), Some(ITEM));
    }
}
