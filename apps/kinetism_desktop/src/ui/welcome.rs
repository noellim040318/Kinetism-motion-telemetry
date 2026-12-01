//! Patient home and exercise-plan approval screens.

use crate::app::{KinetismApp, MeasureStage, Screen};
use crate::clinical::Movement;
use crate::grading::{exercise_level, format_grade, suggest_items};
use crate::model::{MeasurementRecord, MmtSource};
use crate::supabase::plans::{Plan, PlanStatus};
use crate::theme;
use crate::ui;
use eframe::egui::{self, RichText, Vec2};

/// Newest record of a movement for the patient, confirmed ones first.
struct MovementGrades<'a> {
    confirmed: Option<&'a MeasurementRecord>,
    provisional: Option<&'a MeasurementRecord>,
}

fn grades_for<'a>(records: &[&'a MeasurementRecord], movement: Movement) -> MovementGrades<'a> {
    // `records_for` is newest first.
    let of_movement = || records.iter().copied().filter(|r| r.movement == movement);
    MovementGrades {
        confirmed: of_movement().find(|r| r.mmt_source == MmtSource::Physio),
        provisional: of_movement().find(|r| r.mmt_source == MmtSource::Auto),
    }
}

/// The level the suggestion starts from: the lowest known grade of the two
/// movements, preferring a confirmed grade. `None` until something is measured.
pub fn suggestion_level(records: &[&MeasurementRecord]) -> Option<u8> {
    Movement::ALL
        .into_iter()
        .filter_map(|m| {
            let g = grades_for(records, m);
            g.confirmed.or(g.provisional).map(|r| r.mmt_grade)
        })
        .min()
        .map(exercise_level)
}

impl KinetismApp {
    pub(crate) fn welcome_screen(&mut self, ui: &mut egui::Ui) {
        let Some(patient) = self.current_patient() else {
            ui::title(ui, "Welcome");
            self.claim_card(ui);
            return;
        };
        ui::eyebrow(ui, "Today");
        ui::title(ui, &format!("Welcome, {}", patient.name));
        let waiting = self.store.pending_count();
        if waiting > 0 {
            ui::chip(
                ui,
                &format!(
                    "{waiting} saved item(s) waiting to upload. They are kept on this computer and send when you are online."
                ),
                theme::WARN,
            );
        }
        ui.add_space(8.0);
        let records = self.store.records_for(&patient.id);
        ui.horizontal_wrapped(|ui| {
            for movement in Movement::ALL {
                let grades = grades_for(&records, movement);
                ui::card(ui, |ui| {
                    ui.set_min_size(Vec2::new(330.0, 150.0));
                    ui::eyebrow(ui, movement.label());
                    match grades.confirmed {
                        Some(r) => {
                            let text = format_grade(r.mmt_grade, r.mmt_modifier);
                            ui.label(RichText::new(format!("{text} / 5")).size(40.0).strong());
                            ui.label(ui::muted(format!(
                                "{} · confirmed by your physiotherapist",
                                r.mmt_title
                            )));
                        }
                        None => {
                            ui.label(RichText::new("Not Assessed").size(28.0).color(theme::MUTED));
                            ui.label(ui::muted(
                                "Your physiotherapist has not confirmed a grade yet.",
                            ));
                        }
                    }
                    if let Some(r) = grades.provisional.filter(|_| grades.confirmed.is_none()) {
                        ui.add_space(4.0);
                        ui.label(ui::small(format!(
                            "Provisional estimate: grade {} (automatic, not confirmed)",
                            r.mmt_grade
                        )));
                    }
                });
            }
        });
        ui.add_space(16.0);
        ui.horizontal(|ui| {
            if ui::primary(ui, "START YOUR DAY").clicked() {
                self.measure.stage = MeasureStage::Sensors;
                self.measure.test = Default::default();
                self.screen = Screen::Measure;
            }
            if ui::secondary(ui, "My exercise plan").clicked() {
                self.screen = Screen::Approval;
            }
            let unread = self.unread_message_count();
            let label = if unread > 0 {
                format!("Messages ({unread} new)")
            } else {
                "Messages".to_string()
            };
            if ui::secondary(ui, &label).clicked() {
                self.inbox = Default::default();
                self.screen = Screen::Messages;
            }
        });
    }

    /// A patient login with no patient record yet: link it with the code the
    /// physiotherapist gave. A wrong code never says why it failed.
    fn claim_card(&mut self, ui: &mut egui::Ui) {
        use crate::supabase::invites::{ClaimStatus, normalize_code};
        ui::card(ui, |ui| {
            ui::eyebrow(ui, "Link your account");
            ui.label(
                "Your account is not linked to a patient record yet. Enter the invitation code your physiotherapist gave you.",
            );
            ui.add_space(6.0);
            ui.add(
                egui::TextEdit::singleline(&mut self.inbox.claim_code)
                    .hint_text("XXXX-XXXX-XXXX-XXXX-XXXX-XXXX")
                    .font(egui::TextStyle::Monospace)
                    .desired_width(380.0),
            );
            let well_formed = normalize_code(&self.inbox.claim_code).is_some();
            if !self.inbox.claim_code.trim().is_empty() && !well_formed {
                ui.label(ui::small(
                    "The code has 24 letters and numbers (A to F and 0 to 9).",
                ));
            }
            let busy = self.store.claim_busy;
            let label = if busy {
                "Checking…"
            } else {
                "Link my account"
            };
            if ui::primary_enabled(ui, well_formed && !busy, label).clicked() {
                let code = self.inbox.claim_code.clone();
                self.store.claim_invite(&code);
            }
            match &self.store.claim_result {
                Some(Ok(ClaimStatus::Linked { .. })) => {
                    self.inbox.claim_code.clear();
                    ui.label(RichText::new("Linked. Loading your record…").color(theme::GOOD));
                }
                Some(Ok(status)) => {
                    if let Some(text) = status.message() {
                        ui.label(RichText::new(text).color(theme::WARN));
                    }
                }
                Some(Err(e)) => {
                    ui.label(RichText::new(e.as_str()).color(theme::ERROR));
                }
                None => {}
            }
            ui.add_space(4.0);
            ui.label(ui::small(
                "No code yet? Ask your physiotherapist to create an invitation for you. Never share your code with anyone else.",
            ));
        });
    }

    pub(crate) fn approval_screen(&mut self, ui: &mut egui::Ui) {
        let Some(patient) = self.current_patient() else {
            self.screen = Screen::Welcome;
            return;
        };
        let now = chrono::Utc::now();
        ui::eyebrow(ui, "Exercise plan");
        ui::title(ui, "Your exercise plan");
        ui.add_space(6.0);
        let latest: Option<Plan> = self
            .store
            .plans_for(&patient.id)
            .first()
            .map(|p| (*p).clone());
        let status = latest.as_ref().map(|p| p.effective_status(now));
        match (&latest, status) {
            (Some(plan), Some(status)) => {
                self.plan_card(ui, plan, status);
            }
            _ => {
                ui.label(ui::muted(
                    "No plan has been sent to your physiotherapist yet.",
                ));
            }
        }
        let can_propose = !matches!(status, Some(PlanStatus::Pending | PlanStatus::Approved));
        if can_propose {
            ui.add_space(12.0);
            self.suggestion_card(ui, &patient.id);
        }
        if let Some(error) = &self.store.plan_error {
            ui.add_space(6.0);
            ui.label(RichText::new(error.as_str()).color(theme::ERROR));
        }
    }

    fn plan_card(&mut self, ui: &mut egui::Ui, plan: &Plan, status: PlanStatus) {
        let color = match status {
            PlanStatus::Approved => theme::GOOD,
            PlanStatus::Pending | PlanStatus::ChangesRequested => theme::WARN,
            PlanStatus::Rejected | PlanStatus::Expired => theme::ERROR,
        };
        ui::card(ui, |ui| {
            ui.horizontal(|ui| {
                ui::chip(ui, status.label(), color);
                ui.label(ui::muted(format!("Plan version {}", plan.version)));
            });
            match status {
                PlanStatus::Pending => {
                    ui.label(
                        RichText::new("Waiting for Physiotherapist Approval")
                            .size(20.0)
                            .strong(),
                    );
                    ui.label(ui::muted(
                        "You cannot start these exercises until your physiotherapist approves them.",
                    ));
                }
                PlanStatus::Approved => {
                    ui.label(ui::muted(
                        "Your physiotherapist approved this plan. A caregiver should be ready for passive and assisted exercises.",
                    ));
                }
                PlanStatus::ChangesRequested | PlanStatus::Rejected | PlanStatus::Expired => {
                    if !plan.decision_notes.is_empty() {
                        ui.label(format!("Physiotherapist note: {}", plan.decision_notes));
                    }
                    ui.label(ui::muted("You can send a new plan below."));
                }
            }
            ui.add_space(6.0);
            for item in &plan.items {
                ui.label(format!(
                    "• {} · {} · {} reps{}",
                    exercise_name(&item.exercise_key),
                    mode_name(&item.assistance_mode),
                    item.reps.unwrap_or(0),
                    if item.caregiver_required {
                        " · caregiver needed"
                    } else {
                        ""
                    }
                ));
                if !item.caregiver_instructions.is_empty() {
                    ui.label(ui::small(format!("   {}", item.caregiver_instructions)));
                }
                if !item.resistance_note.is_empty() {
                    ui.label(ui::small(format!(
                        "   Resistance (your physiotherapist applies it): {}",
                        item.resistance_note
                    )));
                }
            }
            if status == PlanStatus::Approved {
                ui.add_space(8.0);
                ui.horizontal(|ui| {
                    if ui::primary(ui, "Caregiver instructions").clicked() {
                        self.screen = Screen::Caregiver;
                    }
                    if ui::secondary(ui, "Today's session summary").clicked() {
                        self.screen = Screen::Summary;
                    }
                });
            }
        });
    }

    fn suggestion_card(&mut self, ui: &mut egui::Ui, patient_id: &str) {
        let records = self.store.records_for(patient_id);
        let Some(level) = suggestion_level(&records) else {
            ui.label(ui::muted(
                "Complete a shoulder or elbow check first. Your plan is suggested from it.",
            ));
            return;
        };
        let items = suggest_items(level);
        ui::card(ui, |ui| {
            ui::eyebrow(ui, "Suggested plan (needs approval)");
            ui.label(ui::muted(format!(
                "Exercise level {level}, suggested by automatic rules from your latest checks. Not a diagnosis."
            )));
            for item in &items {
                ui.label(format!(
                    "• {} · {} · {} reps",
                    exercise_name(item.exercise_key),
                    mode_name(item.assistance_mode),
                    item.reps
                ));
            }
            ui.add_space(6.0);
            let enabled = !self.store.plan_busy;
            let label = if self.store.plan_busy {
                "Sending…"
            } else {
                "Send to physiotherapist for approval"
            };
            if ui::primary_enabled(ui, enabled, label).clicked() {
                self.store.propose_plan(
                    patient_id,
                    &format!("Rule-based suggestion for exercise level {level}"),
                    items,
                );
            }
        });
    }
}

pub(super) fn exercise_name(key: &str) -> &'static str {
    match key {
        "pnf_d1" => "PNF D1 slice",
        "pnf_d2" => "PNF D2 slice",
        "tabletop_slide" => "Tabletop sliding",
        "supine_lift" => "Supine lift",
        "isometric_hold" => "Isometric hold",
        "antigravity_raise" => "Anti-gravity raise",
        "functional_reach" => "Functional reach",
        _ => "Exercise",
    }
}

pub(super) fn mode_name(mode: &str) -> &'static str {
    match mode {
        "passive" => "passive (caregiver moves the arm)",
        "active_assisted" => "active-assisted",
        "active" => "active",
        "supervised_resistance" => "therapist-supervised resistance",
        _ => "unspecified",
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clinical::{Anthropometrics, Side};
    use crate::model::SOURCE_DESKTOP;

    fn rec(movement: Movement, grade: u8, source: MmtSource) -> MeasurementRecord {
        MeasurementRecord {
            id: format!("{movement:?}{grade}{source:?}"),
            patient_id: "p".into(),
            patient_name: String::new(),
            body_part: String::new(),
            movement,
            side: Some(Side::Right),
            arm: Anthropometrics::default(),
            angle_degrees: 0.0,
            peak_angle_degrees: None,
            force_newtons: 0.0,
            torque_nm: None,
            mmt_grade: grade,
            mmt_title: String::new(),
            mmt_rationale: String::new(),
            mmt_source: source,
            auto_mmt_grade: Some(grade),
            mmt_modifier: None,
            attempt_number: 1,
            elbow_flexion_degrees: None,
            plane_degrees: None,
            recorded_at: None,
            source: SOURCE_DESKTOP.into(),
        }
    }

    #[test]
    fn nothing_measured_means_no_suggestion() {
        assert_eq!(suggestion_level(&[]), None);
    }

    #[test]
    fn the_suggestion_follows_the_weaker_movement_and_prefers_a_confirmed_grade() {
        let shoulder_auto = rec(Movement::ShoulderAbduction, 3, MmtSource::Auto);
        let elbow_auto = rec(Movement::ElbowFlexion, 2, MmtSource::Auto);
        assert_eq!(suggestion_level(&[&shoulder_auto, &elbow_auto]), Some(2));
        // A physiotherapist's grade replaces the automatic estimate.
        let elbow_confirmed = rec(Movement::ElbowFlexion, 4, MmtSource::Physio);
        let records = [&elbow_confirmed, &shoulder_auto, &elbow_auto];
        assert_eq!(suggestion_level(&records), Some(3));
    }

    #[test]
    fn grade_zero_and_one_share_exercise_level_one() {
        let zero = rec(Movement::ShoulderAbduction, 0, MmtSource::Auto);
        let one = rec(Movement::ShoulderAbduction, 1, MmtSource::Auto);
        assert_eq!(suggestion_level(&[&zero]), suggestion_level(&[&one]));
    }

    #[test]
    fn welcome_shows_confirmed_only_and_provisional_separately() {
        let confirmed = rec(Movement::ElbowFlexion, 3, MmtSource::Physio);
        let auto = rec(Movement::ElbowFlexion, 2, MmtSource::Auto);
        let g = grades_for(&[&auto, &confirmed], Movement::ElbowFlexion);
        assert_eq!(g.confirmed.unwrap().mmt_grade, 3);
        assert_eq!(g.provisional.unwrap().mmt_grade, 2);
        let none = grades_for(&[&auto], Movement::ShoulderAbduction);
        assert!(none.confirmed.is_none() && none.provisional.is_none());
    }
}
