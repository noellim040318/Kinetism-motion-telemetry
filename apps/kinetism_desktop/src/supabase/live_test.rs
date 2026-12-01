//! Live checks of the database policies against the Kinetism-Dev project, using
//! SYNTHETIC test accounts only. Ignored by default: run explicitly with
//! `cargo test live_ -- --ignored --nocapture` after setting
//! `KINETISM_TEST_<ROLE>_EMAIL` / `_PASSWORD` for PATIENT_A, PATIENT_B,
//! PHYSIO_ONE and PHYSIO_TWO. Passwords come only from the environment.

use super::client::SupabaseClient;
use super::config::SupabaseConfig;
use serde_json::json;

/// The only project these tests may run against. Anything else is refused
/// before a single request is made.
const EXPECTED_PROJECT_REF: &str = "jyibhybrxxvkwbhzxqmk";

async fn login(role: &str) -> SupabaseClient {
    let cfg = SupabaseConfig::load()
        .expect("config")
        .expect("supabase.json or env not set");
    assert!(
        cfg.url
            .starts_with(&format!("https://{EXPECTED_PROJECT_REF}.supabase.co")),
        "live tests run against Kinetism-Dev ({EXPECTED_PROJECT_REF}) only; the configured project is different"
    );
    let get = |suffix: &str| {
        std::env::var(format!("KINETISM_TEST_{role}_{suffix}"))
            .unwrap_or_else(|_| panic!("set KINETISM_TEST_{role}_{suffix}"))
    };
    let client = SupabaseClient::new(cfg);
    client
        .sign_in_password(&get("EMAIL"), &get("PASSWORD"))
        .await
        .unwrap_or_else(|e| panic!("sign in {role}: {}", e.message));
    client
}

#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project and test accounts"]
async fn live_policies_and_approval_flow() {
    let pa = login("PATIENT_A").await;
    let pb = login("PATIENT_B").await;
    let p1 = login("PHYSIO_ONE").await;
    let p2 = login("PHYSIO_TWO").await;
    let run = chrono::Utc::now().timestamp_millis();

    // Isolation: each patient sees only their own row; each physio only theirs.
    let a_rows = pa.select("patients", &[]).await.unwrap();
    assert_eq!(a_rows.len(), 1, "patient A sees one patient");
    let a_id = a_rows[0]["id"].as_str().unwrap().to_string();
    assert_eq!(pb.select("patients", &[]).await.unwrap().len(), 1);
    let b_id = pb.select("patients", &[]).await.unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_string();
    // A physiotherapist sees the patients assigned to them (possibly several,
    // for example test patients they registered), never the other one's.
    let ids = |rows: Vec<serde_json::Value>| -> Vec<String> {
        rows.iter()
            .filter_map(|r| r["id"].as_str().map(String::from))
            .collect()
    };
    let seen_by_p1 = ids(p1.select("patients", &[]).await.unwrap());
    let seen_by_p2 = ids(p2.select("patients", &[]).await.unwrap());
    assert!(seen_by_p1.contains(&a_id) && !seen_by_p1.contains(&b_id));
    assert!(seen_by_p2.contains(&b_id) && !seen_by_p2.contains(&a_id));

    // Role self-promotion is blocked.
    let me = pa.user().unwrap().id;
    let promote = pa
        .update(
            "profiles",
            &[("id", &format!("eq.{me}"))],
            &json!({"role": "physiotherapist"}),
        )
        .await;
    assert!(
        promote.is_err() || promote.unwrap().is_empty(),
        "no self-promotion"
    );

    // Provisional assessment saves once; retry does not duplicate.
    let cid = format!("live-{run}-a-shoulder");
    let row = json!({"client_id": cid, "patient_id": a_id, "side": "right",
        "movement": "shoulder_abduction", "provisional_grade": 2, "grading_version": "rule-v1"});
    assert!(
        pa.insert_once("mmt_assessments", &row).await.unwrap(),
        "first insert creates"
    );
    assert!(
        !pa.insert_once("mmt_assessments", &row).await.unwrap(),
        "retry is a no-op"
    );

    // Patient cannot write into another patient or confirm own grade.
    let forged = json!({"client_id": format!("live-{run}-forged"), "patient_id": b_id,
        "side": "left", "movement": "elbow_flexion", "provisional_grade": 1});
    assert!(
        pa.insert_once("mmt_assessments", &forged).await.is_err(),
        "cross-patient write refused"
    );
    let confirm = json!({"client_id": format!("live-{run}-self"), "patient_id": a_id, "side": "right",
        "movement": "shoulder_abduction", "status": "confirmed", "clinical_grade": 3, "confirmed_by": me});
    assert!(
        pa.insert_once("mmt_assessments", &confirm).await.is_err(),
        "self-confirmation refused"
    );

    // Plan: pending, cannot be played, cannot be approved by the patient.
    let plan = pa
        .insert(
            "exercise_plans",
            &json!({"patient_id": a_id, "rationale": format!("live test {run}")}),
        )
        .await
        .unwrap();
    let plan_id = plan[0]["id"].as_str().unwrap().to_string();
    let item = pa
        .insert(
            "exercise_plan_items",
            &json!({"plan_id": plan_id, "exercise_key": "pnf_d1",
            "exercise_level": 1, "assistance_mode": "passive", "prescribed_reps": 8,
            "caregiver_required": true}),
        )
        .await
        .unwrap();
    let item_id = item[0]["id"].as_str().unwrap().to_string();
    let session = |tag: &str| {
        json!({"client_id": format!("live-{run}-{tag}"), "patient_id": a_id,
        "plan_item_id": item_id, "game_name": "PNF D1", "exercise_key": "pnf_d1",
        "assistance_mode": "passive", "reps": 8})
    };
    assert!(
        pa.insert_once("game_sessions", &session("early"))
            .await
            .is_err(),
        "pending plan not playable"
    );
    let self_approve = pa
        .update(
            "exercise_plans",
            &[("id", &format!("eq.{plan_id}"))],
            &json!({"status": "approved"}),
        )
        .await;
    assert!(
        self_approve.is_err() || self_approve.unwrap().is_empty(),
        "patient cannot approve"
    );

    // Unassigned physio cannot approve; assigned one can.
    let other = p2
        .update(
            "exercise_plans",
            &[("id", &format!("eq.{plan_id}"))],
            &json!({"status": "approved"}),
        )
        .await;
    assert!(
        other.is_err() || other.unwrap().is_empty(),
        "unassigned physio cannot approve"
    );
    let done = p1
        .update(
            "exercise_plans",
            &[("id", &format!("eq.{plan_id}"))],
            &json!({"status": "approved"}),
        )
        .await
        .unwrap();
    assert_eq!(done.len(), 1, "assigned physio approves");
    assert_eq!(done[0]["decided_by"], p1.user().unwrap().id);

    // Now the session saves; patient B cannot see it.
    assert!(
        pa.insert_once("game_sessions", &session("ok"))
            .await
            .unwrap(),
        "approved plan playable"
    );
    assert!(
        pb.select("game_sessions", &[]).await.unwrap().is_empty(),
        "B cannot read A sessions"
    );

    // Physio confirms the grade; level is stored separately.
    let confirmed = p1
        .update(
            "mmt_assessments",
            &[("client_id", &format!("eq.{cid}"))],
            &json!({"status": "confirmed", "clinical_grade": 3, "clinical_modifier": "plus"}),
        )
        .await
        .unwrap();
    assert_eq!(confirmed[0]["exercise_level"], 3);
    assert_eq!(
        confirmed[0]["provisional_grade"], 2,
        "provisional estimate kept"
    );
}

#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project and test accounts"]
async fn live_record_sync_round_trip() {
    use super::sync::{self, SyncItem};
    use crate::clinical::{Anthropometrics, Movement, Side, mmt_title};
    use crate::model::{MeasurementRecord, MmtSource, SOURCE_DESKTOP};

    let pa = login("PATIENT_A").await;
    let p1 = login("PHYSIO_ONE").await;
    let p2 = login("PHYSIO_TWO").await;
    let run = chrono::Utc::now().timestamp_millis();

    let (patients, _) = sync::pull(&pa).await.unwrap();
    assert_eq!(patients.len(), 1, "patient A pulls only their own record");
    let patient = &patients[0];

    let mut record = MeasurementRecord {
        id: format!("live-{run}-sync"),
        patient_id: patient.id.clone(),
        patient_name: patient.name.clone(),
        body_part: "Shoulder".into(),
        movement: Movement::ShoulderAbduction,
        side: Some(Side::Right),
        arm: Anthropometrics::default(),
        angle_degrees: 55.0,
        peak_angle_degrees: Some(58.0),
        force_newtons: 0.0,
        torque_nm: Some(2.5),
        mmt_grade: 2,
        mmt_title: mmt_title(2).into(),
        mmt_rationale: String::new(),
        mmt_source: MmtSource::Auto,
        auto_mmt_grade: Some(2),
        mmt_modifier: None,
        attempt_number: 1,
        elbow_flexion_degrees: None,
        plane_degrees: None,
        recorded_at: Some(chrono::Utc::now()),
        source: SOURCE_DESKTOP.into(),
    };
    let item = SyncItem::Record(record.clone());
    sync::push(&pa, &item).await.unwrap();
    sync::push(&pa, &item).await.unwrap(); // a retry changes nothing

    let (_, mine) = sync::pull(&pa).await.unwrap();
    let saved: Vec<_> = mine.iter().filter(|r| r.id == record.id).collect();
    assert_eq!(saved.len(), 1, "exactly one copy after a retry");
    assert_eq!(saved[0].mmt_source, MmtSource::Auto);
    assert_eq!(saved[0].mmt_grade, 2);

    // The unassigned physiotherapist cannot see it, and cannot confirm it.
    let (_, other) = sync::pull(&p2).await.unwrap();
    assert!(other.iter().all(|r| r.id != record.id));
    record.mmt_source = MmtSource::Physio;
    record.mmt_grade = 3;
    assert!(
        sync::push(&p2, &SyncItem::Record(record.clone()))
            .await
            .is_err(),
        "unassigned physio refused"
    );

    // The assigned physiotherapist confirms; the estimate stays provisional.
    sync::push(&p1, &SyncItem::Record(record.clone()))
        .await
        .unwrap();
    let (_, seen) = sync::pull(&pa).await.unwrap();
    let confirmed = seen.iter().find(|r| r.id == record.id).unwrap();
    assert_eq!(confirmed.mmt_source, MmtSource::Physio);
    assert_eq!(
        (confirmed.mmt_grade, confirmed.auto_mmt_grade),
        (3, Some(2))
    );
}

#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project and test accounts"]
async fn live_plan_proposal_and_approval() {
    use super::plans::{self, PlanStatus};
    use crate::grading::suggest_items;
    use serde_json::json;

    let pa = login("PATIENT_A").await;
    let p1 = login("PHYSIO_ONE").await;
    let patient_id = pa.select("patients", &[]).await.unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_string();

    plans::propose(&pa, &patient_id, "live proposal test", &suggest_items(2))
        .await
        .unwrap();
    let mine = plans::pull_plans(&pa).await.unwrap();
    let newest = mine.first().expect("a plan");
    assert_eq!(newest.status, PlanStatus::Pending);
    assert_eq!(newest.items.len(), 2, "both suggested items were saved");
    let id = newest.id.clone();

    let approved = p1
        .update(
            "exercise_plans",
            &[("id", &format!("eq.{id}"))],
            &json!({"status": "approved", "decision_notes": "ok"}),
        )
        .await
        .unwrap();
    assert_eq!(approved.len(), 1);
    let after = plans::pull_plans(&pa).await.unwrap();
    let plan = after.iter().find(|p| p.id == id).unwrap();
    assert!(plan.is_playable(chrono::Utc::now()));
    assert_eq!(plan.decision_notes, "ok");
}

#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project and test accounts"]
async fn live_physio_dashboard_actions() {
    use super::physio::{self, Action, Decision};
    use super::plans::{self, PlanStatus};
    use crate::grading::suggest_items;

    let pa = login("PATIENT_A").await;
    let p1 = login("PHYSIO_ONE").await;
    let p2 = login("PHYSIO_TWO").await;
    let run = chrono::Utc::now().timestamp_millis();
    let patient_id = pa.select("patients", &[]).await.unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_string();

    plans::propose(&pa, &patient_id, "dashboard test", &suggest_items(1))
        .await
        .unwrap();
    let plan = plans::pull_plans(&p1).await.unwrap().remove(0);
    assert_eq!(plan.status, PlanStatus::Pending);

    // Notification reached the assigned physiotherapist only.
    let extras = physio::pull_extras(&p1).await.unwrap();
    assert!(extras.notices.iter().any(|n| n.kind == "plan_pending"));
    assert!(extras.logins.contains_key(&patient_id));

    let decide = |decision, notes: &str| Action::DecidePlan {
        plan_id: plan.id.clone(),
        decision,
        notes: notes.into(),
        valid_until: None,
    };
    // Unassigned physiotherapist and the patient cannot decide.
    assert!(
        physio::run(&p2, &decide(Decision::Approve, ""))
            .await
            .is_err()
    );
    assert!(
        physio::run(&pa, &decide(Decision::Approve, ""))
            .await
            .is_err()
    );
    // A change request needs a note; the edit applies while pending.
    assert!(
        physio::run(&p1, &decide(Decision::RequestChanges, ""))
            .await
            .is_err()
    );
    let item = plan.items[0].id.clone();
    physio::run(
        &p1,
        &Action::EditReps {
            item_id: item,
            reps: 6,
        },
    )
    .await
    .unwrap();
    physio::run(&p1, &decide(Decision::RequestChanges, "fewer reps please"))
        .await
        .unwrap();
    let after = plans::pull_plans(&pa).await.unwrap();
    let seen = after.iter().find(|p| p.id == plan.id).unwrap();
    assert_eq!(seen.status, PlanStatus::ChangesRequested);
    assert_eq!(seen.decision_notes, "fewer reps please");
    assert_eq!(seen.items[0].reps, Some(6));
    // A decided plan cannot be decided again, and its items are frozen.
    assert!(
        physio::run(&p1, &decide(Decision::Approve, ""))
            .await
            .is_err()
    );
    let again = Action::EditReps {
        item_id: seen.items[0].id.clone(),
        reps: 9,
    };
    assert!(physio::run(&p1, &again).await.is_err());

    // Messages: sent once, visible to the patient.
    let login_id = physio::pull_extras(&p1).await.unwrap().logins[&patient_id].clone();
    let msg = Action::SendMessage {
        client_id: format!("live-{run}-msg"),
        patient_id: patient_id.clone(),
        recipient_id: login_id,
        body: "see your plan".into(),
    };
    physio::run(&p1, &msg).await.unwrap();
    physio::run(&p1, &msg).await.unwrap(); // retry does not duplicate
    let mine = physio::pull_extras(&pa).await.unwrap().messages;
    assert!(mine.iter().any(|m| m.body == "see your plan"));
    assert!(
        physio::pull_extras(&p2)
            .await
            .unwrap()
            .messages
            .iter()
            .all(|m| m.patient_id != patient_id)
    );
}

#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project and test accounts"]
async fn live_game_session_sync_requires_an_approved_plan() {
    use super::plans::{self, PlanStatus};
    use super::sync::{self, SyncItem};
    use crate::clinical::Side;
    use crate::grading::suggest_items;
    use crate::model::{GameLevel, GameSession, SOURCE_DESKTOP};
    use serde_json::json;

    let pa = login("PATIENT_A").await;
    let pb = login("PATIENT_B").await;
    let p1 = login("PHYSIO_ONE").await;
    let run = chrono::Utc::now().timestamp_millis();
    let patient_id = pa.select("patients", &[]).await.unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_string();

    plans::propose(&pa, &patient_id, "session sync test", &suggest_items(3))
        .await
        .unwrap();
    let plan = plans::pull_plans(&pa).await.unwrap().remove(0);
    assert_eq!(plan.status, PlanStatus::Pending);
    let item = plan
        .items
        .iter()
        .find(|i| i.exercise_key == "pnf_d1")
        .unwrap();
    let make = |tag: &str| GameSession {
        id: format!("live-{run}-{tag}"),
        patient_id: patient_id.clone(),
        patient_name: String::new(),
        side: Side::Right,
        level: GameLevel::PnfD1,
        score_percent: 70.0,
        points: 500,
        stars: 2,
        reps: 8,
        clean_reps: 5,
        bombs_hit: 0,
        max_combo: 3,
        accuracy_percent: 66.0,
        completion_percent: 100.0,
        duration_seconds: 50.0,
        max_elevation_deg: 110.0,
        recorded_at: Some(chrono::Utc::now()),
        source: SOURCE_DESKTOP.into(),
        plan_item_id: Some(item.id.clone()),
        assistance_mode: Some(item.assistance_mode.clone()),
    };

    // Pending plan: the database refuses the session.
    let early = SyncItem::Game(Box::new(make("early")));
    assert!(
        sync::push(&pa, &early).await.is_err(),
        "pending plan not playable"
    );

    p1.update(
        "exercise_plans",
        &[("id", &format!("eq.{}", plan.id))],
        &json!({"status": "approved"}),
    )
    .await
    .unwrap();

    let ok = SyncItem::Game(Box::new(make("ok")));
    sync::push(&pa, &ok).await.unwrap();
    sync::push(&pa, &ok).await.unwrap(); // a retry changes nothing
    let mine = sync::pull_games(&pa).await.unwrap();
    assert_eq!(
        mine.iter()
            .filter(|g| g.id == format!("live-{run}-ok"))
            .count(),
        1
    );
    let saved = mine
        .iter()
        .find(|g| g.id == format!("live-{run}-ok"))
        .unwrap();
    assert_eq!(
        (saved.points, saved.reps, saved.level),
        (500, 8, GameLevel::PnfD1)
    );

    // The assigned physiotherapist can read it; another patient cannot; a
    // physiotherapist cannot create sessions for the patient.
    assert!(
        sync::pull_games(&p1)
            .await
            .unwrap()
            .iter()
            .any(|g| g.id == saved.id)
    );
    assert!(
        sync::pull_games(&pb)
            .await
            .unwrap()
            .iter()
            .all(|g| g.id != saved.id)
    );
    let by_physio = SyncItem::Game(Box::new(make("by-physio")));
    assert!(sync::push(&p1, &by_physio).await.is_err());

    // A session must match its item: a different assistance mode is refused.
    let mut wrong = make("wrong-mode");
    wrong.assistance_mode = Some(
        if item.assistance_mode == "passive" {
            "active"
        } else {
            "passive"
        }
        .into(),
    );
    assert!(
        sync::push(&pa, &SyncItem::Game(Box::new(wrong)))
            .await
            .is_err()
    );
}

#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project and test accounts"]
async fn live_physio_creates_a_patient_and_is_assigned() {
    use super::physio::{self, Action};
    use crate::clinical::Side;

    let pa = login("PATIENT_A").await;
    let p1 = login("PHYSIO_ONE").await;
    let p2 = login("PHYSIO_TWO").await;
    let run = chrono::Utc::now().timestamp_millis();
    let (p1_id, p2_id) = (p1.user().unwrap().id, p2.user().unwrap().id);
    let code = format!("LIVE-{run}");
    let create = |code: &str, by: &str| Action::CreatePatient {
        name: "Live Test Patient".into(),
        code: code.into(),
        side: Side::Left,
        created_by: by.into(),
    };

    // The physiotherapist registers a patient.
    physio::run(&p1, &create(&code, &p1_id)).await.unwrap();
    let filter = format!("eq.{code}");
    let mine = p1
        .select("patients", &[("patient_code", filter.as_str())])
        .await
        .unwrap();
    assert_eq!(mine.len(), 1, "the creator can read the new patient");
    let row = &mine[0];
    assert_eq!(row["full_name"], "Live Test Patient");
    assert_eq!(row["affected_side"], "left");
    assert_eq!(row["created_by"], p1_id.as_str());
    assert!(row["user_id"].is_null(), "no login is linked at creation");
    let new_id = row["id"].as_str().unwrap().to_string();

    // The trigger assigned the creator to the patient.
    let extras = physio::pull_extras(&p1).await.unwrap();
    assert_eq!(
        extras.physios.get(&new_id).map(String::as_str),
        Some(p1_id.as_str()),
        "the creating physiotherapist is assigned"
    );

    // Nobody else can see it.
    assert!(
        p2.select("patients", &[("patient_code", filter.as_str())])
            .await
            .unwrap()
            .is_empty(),
        "an unassigned physiotherapist cannot see it"
    );
    assert!(
        pa.select("patients", &[("patient_code", filter.as_str())])
            .await
            .unwrap()
            .is_empty(),
        "another patient cannot see it"
    );

    // A repeated code is refused with a clear message.
    let dup = physio::run(&p1, &create(&code, &p1_id)).await.unwrap_err();
    assert!(dup.message.contains("already used"), "{}", dup.message);

    // Neither a patient account nor a spoofed creator can register a patient.
    assert!(
        physio::run(
            &pa,
            &create(&format!("LIVE-{run}-pa"), &pa.user().unwrap().id)
        )
        .await
        .is_err(),
        "a patient account cannot register patients"
    );
    assert!(
        physio::run(&p1, &create(&format!("LIVE-{run}-spoof"), &p2_id))
            .await
            .is_err(),
        "created_by must be the signed-in physiotherapist"
    );
    // Test patients stay in Kinetism-Dev: authenticated users cannot delete them.
}

#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project and test accounts"]
async fn live_patient_and_physio_messages() {
    use super::physio::{self, Action};

    let pa = login("PATIENT_A").await;
    let pb = login("PATIENT_B").await;
    let p1 = login("PHYSIO_ONE").await;
    let p2 = login("PHYSIO_TWO").await;
    let run = chrono::Utc::now().timestamp_millis();
    let (pa_id, p1_id, p2_id) = (
        pa.user().unwrap().id,
        p1.user().unwrap().id,
        p2.user().unwrap().id,
    );
    let patient_id = pa.select("patients", &[]).await.unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_string();

    // The patient can find out who their physiotherapist is.
    let extras = physio::pull_extras(&pa).await.unwrap();
    assert_eq!(
        extras.physios.get(&patient_id).map(String::as_str),
        Some(p1_id.as_str()),
        "the patient reads their assignment"
    );

    let message = |tag: &str, to: &str, body: &str| Action::SendMessage {
        client_id: format!("live-{run}-{tag}"),
        patient_id: patient_id.clone(),
        recipient_id: to.to_string(),
        body: body.to_string(),
    };

    // Patient to the assigned physiotherapist; a retry does not duplicate.
    let hello = format!("hello {run}");
    physio::run(&pa, &message("up", &p1_id, &hello))
        .await
        .unwrap();
    physio::run(&pa, &message("up", &p1_id, &hello))
        .await
        .unwrap();
    // Not to an unassigned physiotherapist.
    assert!(
        physio::run(&pa, &message("wrong", &p2_id, "not for you"))
            .await
            .is_err(),
        "a patient can message only their own physiotherapist"
    );
    // Not as someone else's patient.
    assert!(
        physio::run(&pb, &message("pb", &p1_id, "intruder"))
            .await
            .is_err(),
        "another patient cannot write into this thread"
    );

    let seen = physio::pull_extras(&p1).await.unwrap().messages;
    let incoming: Vec<_> = seen.iter().filter(|m| m.body == hello).collect();
    assert_eq!(incoming.len(), 1, "delivered once");
    assert_eq!(incoming[0].recipient_id, p1_id);
    assert!(!incoming[0].read, "unread for the physiotherapist");
    let incoming_id = incoming[0].id.clone();
    assert!(
        physio::pull_extras(&p2)
            .await
            .unwrap()
            .messages
            .iter()
            .all(|m| m.body != hello),
        "an unassigned physiotherapist cannot read it"
    );
    assert!(
        physio::pull_extras(&pb)
            .await
            .unwrap()
            .messages
            .iter()
            .all(|m| m.body != hello),
        "another patient cannot read it"
    );

    // Only the recipient can mark a message as read.
    physio::run(&pa, &Action::MarkMessagesRead(vec![incoming_id.clone()]))
        .await
        .unwrap();
    let after_sender = physio::pull_extras(&p1).await.unwrap().messages;
    assert!(
        !after_sender
            .iter()
            .find(|m| m.id == incoming_id)
            .unwrap()
            .read,
        "the sender cannot mark their own message as read"
    );
    physio::run(&p1, &Action::MarkMessagesRead(vec![incoming_id.clone()]))
        .await
        .unwrap();
    let after_recipient = physio::pull_extras(&p1).await.unwrap().messages;
    assert!(
        after_recipient
            .iter()
            .find(|m| m.id == incoming_id)
            .unwrap()
            .read
    );

    // The physiotherapist replies to the patient's login.
    let login_id = physio::pull_extras(&p1).await.unwrap().logins[&patient_id].clone();
    assert_eq!(login_id, pa_id);
    let reply = format!("reply {run}");
    physio::run(&p1, &message("down", &login_id, &reply))
        .await
        .unwrap();
    let got = physio::pull_extras(&pa).await.unwrap();
    let mine = got.messages.iter().find(|m| m.body == reply).unwrap();
    assert_eq!(mine.recipient_id, pa_id);
    assert!(!mine.read);
    assert!(
        got.notices.iter().any(|n| n.kind == "message" && !n.read),
        "the reply raised a notification"
    );
    physio::run(&pa, &Action::MarkMessagesRead(vec![mine.id.clone()]))
        .await
        .unwrap();
    let ids: Vec<String> = got.notices.iter().map(|n| n.id.clone()).collect();
    physio::run(&pa, &Action::MarkNoticesRead(ids))
        .await
        .unwrap();
    let done = physio::pull_extras(&pa).await.unwrap();
    assert!(done.messages.iter().find(|m| m.body == reply).unwrap().read);
    assert!(done.notices.iter().all(|n| n.read));
}

/// Read-only. Run this first: it writes nothing and fails with a clear
/// message if the four accounts or their assignments are not set up.
#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project and test accounts"]
async fn live_00_preflight_accounts_and_assignments() {
    use super::physio;

    let pa = login("PATIENT_A").await;
    let pb = login("PATIENT_B").await;
    let p1 = login("PHYSIO_ONE").await;
    let p2 = login("PHYSIO_TWO").await;
    let id_of = |c: &SupabaseClient| c.user().unwrap().id;
    let role_of = |rows: &[serde_json::Value], id: &str| {
        rows.iter()
            .find(|r| r["id"] == id)
            .and_then(|r| r["role"].as_str().map(String::from))
    };

    for (name, client, want) in [
        ("PATIENT_A", &pa, "patient"),
        ("PATIENT_B", &pb, "patient"),
        ("PHYSIO_ONE", &p1, "physiotherapist"),
        ("PHYSIO_TWO", &p2, "physiotherapist"),
    ] {
        let me = id_of(client);
        let rows = client
            .select("profiles", &[("select", "id,role")])
            .await
            .unwrap();
        assert_eq!(
            role_of(&rows, &me).as_deref(),
            Some(want),
            "{name} must have the role {want} (the role is set by an administrator)"
        );
    }

    let a_rows = pa.select("patients", &[]).await.unwrap();
    let b_rows = pb.select("patients", &[]).await.unwrap();
    assert_eq!(
        a_rows.len(),
        1,
        "PATIENT_A must be linked to exactly one patient record"
    );
    assert_eq!(
        b_rows.len(),
        1,
        "PATIENT_B must be linked to exactly one patient record"
    );
    let (a_id, b_id) = (
        a_rows[0]["id"].as_str().unwrap().to_string(),
        b_rows[0]["id"].as_str().unwrap().to_string(),
    );
    assert_ne!(a_id, b_id);

    let seen = |rows: Vec<serde_json::Value>| -> Vec<String> {
        rows.iter()
            .filter_map(|r| r["id"].as_str().map(String::from))
            .collect()
    };
    let seen_by_p1 = seen(p1.select("patients", &[]).await.unwrap());
    let seen_by_p2 = seen(p2.select("patients", &[]).await.unwrap());
    assert!(
        seen_by_p1.contains(&a_id),
        "PHYSIO_ONE must be assigned to PATIENT_A's record"
    );
    assert!(
        !seen_by_p1.contains(&b_id),
        "PHYSIO_ONE must NOT be assigned to PATIENT_B"
    );
    assert!(
        seen_by_p2.contains(&b_id) && !seen_by_p2.contains(&a_id),
        "PHYSIO_TWO must be assigned to PATIENT_B only"
    );
    let physios = physio::pull_extras(&pa).await.unwrap().physios;
    assert_eq!(
        physios.get(&a_id).map(String::as_str),
        Some(id_of(&p1).as_str()),
        "PATIENT_A's assigned physiotherapist is PHYSIO_ONE"
    );
    println!("preflight ok: roles, links and assignments are as the live tests expect");
}

#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project and test accounts"]
async fn live_rls_refuses_spoofed_identities_and_cross_access() {
    use super::physio::{self, Action};

    let pa = login("PATIENT_A").await;
    let pb = login("PATIENT_B").await;
    let p1 = login("PHYSIO_ONE").await;
    let p2 = login("PHYSIO_TWO").await;
    let run = chrono::Utc::now().timestamp_millis();
    let (pa_id, p1_id, p2_id) = (
        pa.user().unwrap().id,
        p1.user().unwrap().id,
        p2.user().unwrap().id,
    );
    let a_patient = pa.select("patients", &[]).await.unwrap()[0]["id"]
        .as_str()
        .unwrap()
        .to_string();
    let refused = |r: Result<bool, super::client::SbError>| r.is_err();

    // Clinical records: a creator identity cannot be spoofed.
    let assessment = |tag: &str, extra: serde_json::Value| {
        let mut row = json!({"client_id": format!("live-{run}-{tag}"), "patient_id": a_patient,
            "side": "right", "movement": "shoulder_abduction", "provisional_grade": 2});
        row.as_object_mut()
            .unwrap()
            .extend(extra.as_object().unwrap().clone());
        row
    };
    assert!(
        refused(
            pa.insert_once(
                "mmt_assessments",
                &assessment("spoof-by", json!({"recorded_by": p1_id}))
            )
            .await
        ),
        "a patient cannot record an assessment as someone else"
    );
    assert!(
        refused(
            p2.insert_once("mmt_assessments", &assessment("p2", json!({})))
                .await
        ),
        "an unassigned physiotherapist cannot write a patient's assessment"
    );
    assert!(
        refused(
            p2.insert_once(
                "mmt_assessments",
                &assessment(
                    "p2-confirm",
                    json!({"status": "confirmed", "clinical_grade": 3,
                           "confirmed_by": p2_id, "confirmed_at": chrono::Utc::now()})
                )
            )
            .await
        ),
        "an unassigned physiotherapist cannot confirm a grade"
    );
    assert!(
        refused(
            p1.insert_once(
                "mmt_assessments",
                &assessment(
                    "p1-forged-confirm",
                    json!({"status": "confirmed", "clinical_grade": 3,
                           "confirmed_by": p2_id, "confirmed_at": chrono::Utc::now()})
                )
            )
            .await
        ),
        "a physiotherapist cannot confirm a grade in another physiotherapist's name"
    );

    // Measurements: only the patient's own device writes them.
    let measurement = json!({"client_id": format!("live-{run}-m"), "patient_id": a_patient,
        "movement": "shoulder_abduction", "side": "right", "peak_angle_deg": 80});
    assert!(
        refused(p1.insert_once("movement_measurements", &measurement).await),
        "a physiotherapist cannot insert a patient's measurements"
    );
    assert!(
        refused(pb.insert_once("movement_measurements", &measurement).await),
        "another patient cannot insert them either"
    );

    // Patient records: no spoofed creator, no taking over a login.
    for (tag, row) in [
        (
            "creator",
            json!({"patient_code": format!("LIVE-{run}-x1"), "full_name": "Spoof",
                   "created_by": p1_id, "user_id": pa_id}),
        ),
        (
            "login",
            json!({"patient_code": format!("LIVE-{run}-x2"), "full_name": "Spoof",
                   "created_by": pa_id, "user_id": p1_id}),
        ),
    ] {
        assert!(
            pa.insert("patients", &row).await.is_err(),
            "patient insert with a spoofed {tag} is refused"
        );
    }

    // Game sessions: another patient cannot write into A's record.
    let session = json!({"client_id": format!("live-{run}-gs"), "patient_id": a_patient,
        "plan_item_id": "00000000-0000-0000-0000-000000000000", "game_name": "PNF D1",
        "exercise_key": "pnf_d1", "assistance_mode": "passive", "reps": 1});
    assert!(refused(pb.insert_once("game_sessions", &session).await));

    // Messages: sender cannot be spoofed, and only the two parties read them.
    let spoofed_sender = json!({"client_id": format!("live-{run}-msg-spoof"),
        "patient_id": a_patient, "sender_id": p1_id, "recipient_id": pa_id, "body": "forged"});
    assert!(
        refused(pa.insert_once("messages", &spoofed_sender).await),
        "a message cannot claim another sender"
    );
    let from_p2 = Action::SendMessage {
        client_id: format!("live-{run}-msg-p2"),
        patient_id: a_patient.clone(),
        recipient_id: pa_id.clone(),
        body: "from an unassigned physiotherapist".into(),
    };
    assert!(
        physio::run(&p2, &from_p2).await.is_err(),
        "an unassigned physiotherapist cannot message the patient"
    );
    let from_pb = Action::SendMessage {
        client_id: format!("live-{run}-msg-pb"),
        patient_id: a_patient.clone(),
        recipient_id: p1_id.clone(),
        body: "from another patient".into(),
    };
    assert!(
        physio::run(&pb, &from_pb).await.is_err(),
        "another patient cannot message A's physiotherapist about A"
    );
    for (who, client) in [("PATIENT_B", &pb), ("PHYSIO_TWO", &p2)] {
        let rows = client
            .select(
                "messages",
                &[("patient_id", format!("eq.{a_patient}").as_str())],
            )
            .await
            .unwrap();
        assert!(rows.is_empty(), "{who} reads none of A's messages");
    }
    // Notifications: reminders only from the assigned physiotherapist.
    let reminder = json!({"recipient_id": p1_id, "patient_id": a_patient,
        "type": "reminder", "body": "forged reminder"});
    assert!(pa.insert("notifications", &reminder).await.is_err());
    assert!(
        p2.insert(
            "notifications",
            &json!({"recipient_id": pa_id, "patient_id": a_patient,
                    "type": "reminder", "body": "not my patient"})
        )
        .await
        .is_err()
    );
    println!("RLS: every spoofed or cross-account write above was refused");
}

/// Needs the invitation migration applied to Kinetism-Dev first. Creates one
/// synthetic patient record per run (code LIVE-<timestamp>) and, when the project
/// auto-confirms email, one throwaway patient login (kin-live-<timestamp>@example.test).
#[tokio::test]
#[ignore = "needs the live Kinetism-Dev project, the invitation migration and test accounts"]
async fn live_invitations_create_revoke_and_claim() {
    use super::client::{SignUpOutcome, SupabaseClient};
    use super::invites::{self, ClaimStatus, InviteStatus};
    use super::physio::{self, Action};
    use crate::clinical::Side;

    let pb = login("PATIENT_B").await;
    let p1 = login("PHYSIO_ONE").await;
    let p2 = login("PHYSIO_TWO").await;
    let run = chrono::Utc::now().timestamp_millis();
    let p1_id = p1.user().unwrap().id;

    // A physiotherapist registers a patient (no login yet).
    let code = format!("LIVE-{run}");
    physio::run(
        &p1,
        &Action::CreatePatient {
            name: "Live Test Patient".into(),
            code: code.clone(),
            side: Side::Right,
            created_by: p1_id.clone(),
        },
    )
    .await
    .unwrap();
    let filter = format!("eq.{code}");
    let record = p1
        .select("patients", &[("patient_code", filter.as_str())])
        .await
        .unwrap();
    let patient_id = record[0]["id"].as_str().unwrap().to_string();

    // Only the assigned physiotherapist can invite.
    assert!(
        invites::create(&p2, &patient_id).await.is_err(),
        "unassigned"
    );
    assert!(
        invites::create(&pb, &patient_id).await.is_err(),
        "a patient"
    );

    // Create: the code comes back once; the stored row has no readable hash.
    let first = invites::create(&p1, &patient_id).await.unwrap();
    assert!(invites::normalize_code(&first.code).is_some());
    let seen = invites::pull_invites(&p1).await.unwrap();
    let mine = invites::latest_for(&seen, &patient_id).expect("the invitation is listed");
    assert_eq!(mine.status(chrono::Utc::now()), InviteStatus::Active);
    let days = (mine.expires_at - chrono::Utc::now()).num_hours();
    assert!(
        (166..=168).contains(&days),
        "expires in 7 days, got {days} hours"
    );
    assert!(
        p1.select("patient_invites", &[("select", "token_hash")])
            .await
            .is_err(),
        "the hash is not readable"
    );
    assert!(
        invites::pull_invites(&p2)
            .await
            .unwrap()
            .iter()
            .all(|i| i.patient_id != patient_id),
        "an unassigned physiotherapist sees no invitation"
    );
    assert!(
        invites::pull_invites(&pb).await.unwrap().is_empty(),
        "a patient sees no invitations"
    );

    // Replacing kills the old code; revoking kills the new one.
    let second = invites::create(&p1, &patient_id).await.unwrap();
    assert_ne!(first.code, second.code);
    assert!(invites::revoke(&p2, &patient_id).await.is_err());
    assert_eq!(invites::revoke(&p1, &patient_id).await.unwrap(), 1);
    assert_eq!(invites::revoke(&p1, &patient_id).await.unwrap(), 0);

    // Claims by accounts that must not link: wrong code, already-linked, physiotherapist.
    assert_eq!(
        invites::claim(&pb, &second.code).await.unwrap(),
        ClaimStatus::AlreadyLinked,
        "Patient B already has a record"
    );
    assert_eq!(
        invites::claim(&p1, &second.code).await.unwrap(),
        ClaimStatus::NotAllowed,
        "a physiotherapist cannot claim"
    );

    // A brand-new patient login claims a live code (only if the project
    // auto-confirms email; otherwise this part is reported and skipped).
    let live = invites::create(&p1, &patient_id).await.unwrap();
    let cfg = SupabaseConfig::load().unwrap().unwrap();
    let fresh = SupabaseClient::new(cfg);
    let email = format!("kin-live-{run}@example.test");
    let password = format!("Live-{run}-Test!");
    match fresh.sign_up(&email, &password).await.unwrap() {
        SignUpOutcome::ConfirmEmail => {
            println!("SKIPPED the claim steps: the project requires email confirmation");
        }
        SignUpOutcome::SignedIn(_) => {
            // Rate limit: five wrong codes lock this account, even for the right code.
            for n in 0..5 {
                let wrong = format!("{n:024X}");
                assert_eq!(
                    invites::claim(&fresh, &wrong).await.unwrap(),
                    ClaimStatus::Invalid
                );
            }
            assert_eq!(
                invites::claim(&fresh, &live.code).await.unwrap(),
                ClaimStatus::Locked,
                "locked after five failures"
            );
            // A second throwaway login links with the right code, once.
            let other = SupabaseClient::new(SupabaseConfig::load().unwrap().unwrap());
            let email2 = format!("kin-live-{run}-b@example.test");
            other.sign_up(&email2, &password).await.unwrap();
            assert_eq!(
                invites::claim(&other, &live.code).await.unwrap(),
                ClaimStatus::Linked {
                    patient_id: patient_id.clone()
                }
            );
            assert_eq!(
                invites::claim(&fresh, &live.code).await.unwrap(),
                ClaimStatus::Locked,
                "and the code cannot be used again"
            );
            let after = invites::pull_invites(&p1).await.unwrap();
            assert_eq!(
                invites::latest_for(&after, &patient_id)
                    .unwrap()
                    .status(chrono::Utc::now()),
                InviteStatus::Claimed
            );
            let linked = other.select("patients", &[]).await.unwrap();
            assert_eq!(linked.len(), 1, "the new login sees exactly its record");
            assert_eq!(linked[0]["id"], patient_id.as_str());
            // The physiotherapist can no longer invite: the record has a login.
            assert!(invites::create(&p1, &patient_id).await.is_err());
        }
    }
}
