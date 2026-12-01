//! Physiotherapist patient profile: information, MMT confirmation, plan
//! approval, records, video call and messages.

use crate::app::{KinetismApp, Screen};
use crate::clinical::{Movement, mmt_title};
use crate::grading::{GradeModifier, allows_modifier, format_grade};
use crate::model::{MeasurementRecord, MmtSource, Patient, new_id};
use crate::supabase::physio::{Action, Decision};
use crate::supabase::plans::{Plan, PlanStatus};
use crate::theme;
use crate::ui;
use eframe::egui::{self, RichText};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum ProfileTab {
    #[default]
    Overview,
    Mmt,
    Plans,
    Records,
    Messages,
}

impl ProfileTab {
    const ALL: [(ProfileTab, &'static str); 5] = [
        (ProfileTab::Overview, "Overview"),
        (ProfileTab::Mmt, "MMT status"),
        (ProfileTab::Plans, "Exercise plans"),
        (ProfileTab::Records, "Records"),
        (ProfileTab::Messages, "Messages"),
    ];
}

/// How long an approval lasts. The database applies 90 days when none is sent.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum Expiry {
    /// Leave it to the database default (90 days).
    #[default]
    Default,
    Days(u32),
}

/// Longest approval the picker offers.
pub const MAX_EXPIRY_DAYS: u32 = 365;

impl Expiry {
    pub const PRESETS: [(&'static str, Expiry); 5] = [
        ("Default (90 days)", Expiry::Default),
        ("1 week", Expiry::Days(7)),
        ("2 weeks", Expiry::Days(14)),
        ("4 weeks", Expiry::Days(28)),
        ("6 months", Expiry::Days(182)),
    ];

    /// The end of the approval, counted from `now`.
    pub fn ends_at(
        self,
        now: chrono::DateTime<chrono::Utc>,
    ) -> Option<chrono::DateTime<chrono::Utc>> {
        match self {
            Expiry::Default => None,
            Expiry::Days(d) => {
                Some(now + chrono::Duration::days(i64::from(d.clamp(1, MAX_EXPIRY_DAYS))))
            }
        }
    }
}

/// Form state of the profile screen.
#[derive(Default)]
pub struct ProfileState {
    pub tab: ProfileTab,
    pub notes: String,
    /// How long the next approval lasts.
    pub expiry: Expiry,
    pub message: String,
    pub video_info: bool,
    /// Grade chosen for each movement before it is confirmed.
    pub pick: [Option<(u8, Option<GradeModifier>)>; 2],
    /// Resistance description being typed for each plan item.
    pub resistance_notes: std::collections::HashMap<String, String>,
}

/// Newest record of a movement that no physiotherapist has confirmed yet.
pub fn unconfirmed(
    records: &[&MeasurementRecord],
    movement: Movement,
) -> Option<MeasurementRecord> {
    records
        .iter()
        .find(|r| r.movement == movement)
        .filter(|r| r.mmt_source == MmtSource::Auto)
        .map(|r| (*r).clone())
}

/// The record with the clinician's grade applied. The automatic estimate stays
/// in `auto_mmt_grade`; a modifier is kept only where the protocol has one.
pub fn confirmed_copy(
    record: &MeasurementRecord,
    grade: u8,
    modifier: Option<GradeModifier>,
) -> MeasurementRecord {
    let auto = record.auto_mmt_grade.unwrap_or(record.mmt_grade);
    let mut updated = record.clone();
    updated.mmt_grade = grade.min(5);
    updated.mmt_title = mmt_title(grade).into();
    updated.mmt_source = MmtSource::Physio;
    updated.auto_mmt_grade = Some(auto);
    updated.mmt_modifier = modifier.filter(|_| allows_modifier(grade));
    updated.mmt_rationale = format!(
        "Physiotherapist grade {} ({}). Automatic estimate was {auto}/5 (rule-based, not clinically validated).",
        format_grade(grade, updated.mmt_modifier),
        mmt_title(grade)
    );
    updated
}

impl KinetismApp {
    pub(crate) fn profile_screen(&mut self, ui: &mut egui::Ui) {
        let Some(patient) = self.current_patient() else {
            self.screen = Screen::Patients;
            return;
        };
        ui::eyebrow(ui, "Patient profile");
        ui.horizontal(|ui| {
            ui::title(ui, &patient.name);
            ui.add_space(12.0);
            ui.label(ui::muted(format!("ID {}", patient.code)));
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if ui.button("📹 VIDEO CALL").clicked() {
                    self.profile.video_info = !self.profile.video_info;
                }
                if ui.button("Exercise hub").clicked() {
                    self.screen = Screen::Hub;
                }
            });
        });
        if self.profile.video_info {
            ui::tinted_card(ui, theme::WARN, |ui| {
                ui.label(RichText::new("Video calling is not connected").strong());
                ui.label(ui::muted(
                    "A video provider integration has to be set up before calls can start. No call, link or meeting is created from this button.",
                ));
            });
        }
        let waiting = self
            .store
            .plans_for(&patient.id)
            .iter()
            .filter(|p| p.status == PlanStatus::Pending)
            .count();
        ui.horizontal(|ui| {
            for (tab, label) in ProfileTab::ALL {
                let text = if tab == ProfileTab::Plans && waiting > 0 {
                    format!("{label} ({waiting} waiting)")
                } else {
                    label.to_string()
                };
                ui.selectable_value(&mut self.profile.tab, tab, text);
            }
        });
        ui.separator();
        self.action_banner(ui);
        egui::ScrollArea::vertical()
            .auto_shrink([false; 2])
            .show(ui, |ui| match self.profile.tab {
                ProfileTab::Overview => self.profile_overview(ui, &patient),
                ProfileTab::Mmt => self.profile_mmt(ui, &patient),
                ProfileTab::Plans => self.profile_plans(ui, &patient),
                ProfileTab::Records => self.profile_records(ui, &patient),
                ProfileTab::Messages => self.profile_messages(ui, &patient),
            });
    }

    fn action_banner(&mut self, ui: &mut egui::Ui) {
        match &self.store.action_result {
            Some(Ok(text)) => {
                ui.label(RichText::new(text.as_str()).color(theme::GOOD));
            }
            Some(Err(text)) => {
                ui.label(RichText::new(text.as_str()).color(theme::ERROR));
            }
            None => {}
        }
    }

    fn profile_overview(&mut self, ui: &mut egui::Ui, patient: &Patient) {
        ui::card(ui, |ui| {
            ui.label(format!(
                "Affected side: {}",
                patient.affected_side.map_or("not set", |s| s.label())
            ));
            match patient.arm {
                Some(a) => ui.label(format!(
                    "Arm: biceps {:.1} cm · forearm {:.1} cm · length {:.1} cm",
                    a.bicep_cm, a.forearm_cm, a.arm_length_cm
                )),
                None => ui.label(ui::muted("Arm measurements not entered.")),
            };
        });
        ui.add_space(6.0);
        self.app_access_card(ui, patient);
        ui.add_space(6.0);
        ui::card(ui, |ui| {
            ui::eyebrow(ui, "Recovery progress");
            ui.label(ui::muted(
                "Torque values in progress charts are estimates computed from angle and arm size, not measured.",
            ));
            if ui.button("Open progress charts").clicked() {
                self.progress.audience = crate::app::Audience::Physio;
                self.screen = Screen::Progress;
            }
        });
    }

    /// Let the patient link their own app login with a single-use code. The code
    /// is made by the database, shown once here, and never stored by the app.
    fn app_access_card(&mut self, ui: &mut egui::Ui, patient: &Patient) {
        use crate::supabase::invites::{self, InviteStatus};
        ui::card(ui, |ui| {
            ui::eyebrow(ui, "Patient app access");
            if self.store.patient_logins.contains_key(&patient.id) {
                ui.label(
                    RichText::new("This patient has linked their app account.").color(theme::GOOD),
                );
                return;
            }
            let latest = invites::latest_for(&self.store.invites, &patient.id).cloned();
            let status = latest.as_ref().map(|i| i.status(chrono::Utc::now()));
            match (&latest, status) {
                (Some(i), Some(InviteStatus::Active)) => {
                    ui.label(format!(
                        "Invitation active until {}.",
                        i.expires_at
                            .with_timezone(&chrono::Local)
                            .format("%d %b %Y %H:%M")
                    ));
                }
                (_, Some(s)) => {
                    ui.label(ui::muted(s.label()));
                }
                _ => {
                    ui.label(ui::muted(
                        "No invitation yet. The patient cannot link an app account until you create one.",
                    ));
                }
            }
            if let Some(code) = self
                .store
                .new_invite
                .clone()
                .filter(|i| i.patient_id == patient.id)
            {
                ui::tinted_card(ui, theme::ACCENT, |ui| {
                    ui.label(RichText::new("Give this code to the patient").strong());
                    ui.label(
                        RichText::new(code.code.as_str())
                            .monospace()
                            .size(22.0)
                            .strong(),
                    );
                    ui.label(ui::small(format!(
                        "Shown only now. Valid until {}. Share it privately (in person or by phone), and only with this patient.",
                        code.expires_at.with_timezone(&chrono::Local).format("%d %b %Y %H:%M")
                    )));
                    ui.horizontal(|ui| {
                        if ui.button("Copy").clicked() {
                            ui.ctx().copy_text(code.code.clone());
                        }
                        if ui.button("Hide the code").clicked() {
                            self.store.dismiss_invite();
                        }
                    });
                });
            }
            let active = status == Some(InviteStatus::Active);
            let busy = self.store.invite_busy || self.store.action_busy;
            ui.horizontal(|ui| {
                let label = if active {
                    "Replace invitation (the old code stops working)"
                } else {
                    "Create invitation"
                };
                if ui::primary_enabled(ui, !busy, label).clicked() {
                    self.store.create_invite(&patient.id);
                }
                if active
                    && ui
                        .add_enabled(!busy, egui::Button::new("Revoke invitation"))
                        .clicked()
                {
                    self.store.dismiss_invite();
                    self.store.act(Action::RevokeInvite {
                        patient_id: patient.id.clone(),
                    });
                }
            });
            if let Some(e) = &self.store.invite_error {
                ui.label(RichText::new(e.as_str()).color(theme::ERROR));
            }
        });
    }

    fn profile_mmt(&mut self, ui: &mut egui::Ui, patient: &Patient) {
        ui.label(ui::muted(
            "Sensors cannot tell grade 0 from 1 (palpation) or grade 4 from 5 (manual resistance). Only your confirmed grade becomes the clinical grade.",
        ));
        let owned: Vec<MeasurementRecord> = self
            .store
            .records_for(&patient.id)
            .into_iter()
            .cloned()
            .collect();
        let records: Vec<&MeasurementRecord> = owned.iter().collect();
        for (index, movement) in Movement::ALL.into_iter().enumerate() {
            let newest = records.iter().find(|r| r.movement == movement).copied();
            ui::card(ui, |ui| {
                ui::eyebrow(ui, movement.label());
                let Some(latest) = newest else {
                    ui.label(ui::muted("Not assessed."));
                    return;
                };
                ui.label(format!(
                    "Provisional estimate: grade {} (automatic)",
                    latest.auto_mmt_grade.unwrap_or(latest.mmt_grade)
                ));
                match unconfirmed(&records, movement) {
                    None => {
                        ui.label(
                            RichText::new(format!(
                                "Confirmed: {} / 5 ({})",
                                format_grade(latest.mmt_grade, latest.mmt_modifier),
                                latest.mmt_title
                            ))
                            .color(theme::GOOD)
                            .strong(),
                        );
                    }
                    Some(record) => {
                        let (mut grade, mut modifier) = self.profile.pick[index]
                            .unwrap_or((record.mmt_grade, record.mmt_modifier));
                        ui.horizontal(|ui| {
                            for g in 0..=5u8 {
                                ui.selectable_value(&mut grade, g, g.to_string());
                            }
                            ui.separator();
                            let can = allows_modifier(grade);
                            ui.add_enabled_ui(can, |ui| {
                                ui.selectable_value(&mut modifier, None, "none");
                                ui.selectable_value(&mut modifier, Some(GradeModifier::Minus), "−");
                                ui.selectable_value(&mut modifier, Some(GradeModifier::Plus), "+");
                            });
                        });
                        if !allows_modifier(grade) {
                            modifier = None;
                        }
                        self.profile.pick[index] = Some((grade, modifier));
                        let busy = self.store.action_busy;
                        if ui::primary_enabled(
                            ui,
                            !busy,
                            &format!("Confirm grade {}", format_grade(grade, modifier)),
                        )
                        .clicked()
                        {
                            self.store
                                .add_record(confirmed_copy(&record, grade, modifier));
                            self.profile.pick[index] = None;
                        }
                    }
                }
            });
        }
    }

    fn profile_plans(&mut self, ui: &mut egui::Ui, patient: &Patient) {
        let plans: Vec<Plan> = self
            .store
            .plans_for(&patient.id)
            .into_iter()
            .cloned()
            .collect();
        if plans.is_empty() {
            ui.label(ui::muted("No exercise plans yet."));
            return;
        }
        let now = chrono::Utc::now();
        for plan in plans {
            let status = plan.effective_status(now);
            let color = match status {
                PlanStatus::Approved => theme::GOOD,
                PlanStatus::Pending | PlanStatus::ChangesRequested => theme::WARN,
                PlanStatus::Rejected | PlanStatus::Expired => theme::ERROR,
            };
            ui::card(ui, |ui| {
                ui.horizontal(|ui| {
                    ui::chip(ui, status.label(), color);
                    ui.label(ui::muted(format!("Version {}", plan.version)));
                });
                if !plan.rationale.is_empty() {
                    ui.label(ui::small(plan.rationale.as_str()));
                }
                for item in &plan.items {
                    ui.horizontal(|ui| {
                        ui.label(format!(
                            "• {} · {}{}",
                            item.exercise_key,
                            item.assistance_mode,
                            if item.caregiver_required {
                                " · caregiver"
                            } else {
                                ""
                            }
                        ));
                        if status == PlanStatus::Pending {
                            let reps = item.reps.unwrap_or(8);
                            ui.label(format!("{reps} reps"));
                            if ui.small_button("−").clicked() && reps > 1 {
                                self.store.act(Action::EditReps {
                                    item_id: item.id.clone(),
                                    reps: reps - 1,
                                });
                            }
                            if ui.small_button("+").clicked() {
                                self.store.act(Action::EditReps {
                                    item_id: item.id.clone(),
                                    reps: reps + 1,
                                });
                            }
                        } else {
                            ui.label(format!("{} reps", item.reps.unwrap_or(0)));
                        }
                    });
                    if status == PlanStatus::Pending && item.exercise_level >= 3 {
                        self.resistance_controls(ui, item);
                    } else if !item.resistance_note.is_empty() {
                        ui.label(ui::small(format!(
                            "   Resistance (physiotherapist): {}",
                            item.resistance_note
                        )));
                    }
                }
                if !plan.decision_notes.is_empty() {
                    ui.label(ui::small(format!("Note: {}", plan.decision_notes)));
                }
                if let (PlanStatus::Approved, Some(end)) = (status, plan.valid_until) {
                    ui.label(ui::small(format!(
                        "Valid until {}",
                        end.with_timezone(&chrono::Local).format("%d %b %Y")
                    )));
                }
                if status == PlanStatus::Pending {
                    self.decision_controls(ui, &plan);
                }
            });
        }
    }

    /// Optional supervised-resistance variant of a level 3+ exercise. The
    /// physiotherapist describes and applies any resistance; the app measures
    /// and suggests no load.
    fn resistance_controls(&mut self, ui: &mut egui::Ui, item: &crate::supabase::plans::PlanItem) {
        let on = item.assistance_mode == "supervised_resistance";
        let mut note = self
            .profile
            .resistance_notes
            .get(&item.id)
            .cloned()
            .unwrap_or_else(|| item.resistance_note.clone());
        let busy = self.store.action_busy;
        let mut act = None;
        ui.horizontal(|ui| {
            ui.label(ui::small("   Optional resistance variant:"));
            ui.add(
                egui::TextEdit::singleline(&mut note)
                    .hint_text("Resistance you will apply, in your own words")
                    .desired_width(320.0),
            );
            let has_note = !note.trim().is_empty();
            let label = if on {
                "Save note"
            } else {
                "Make supervised-resistance variant"
            };
            if ui
                .add_enabled(!busy && has_note, egui::Button::new(label))
                .clicked()
            {
                act = Some(true);
            }
            if on
                && ui
                    .add_enabled(!busy, egui::Button::new("Back to active"))
                    .clicked()
            {
                act = Some(false);
            }
        });
        self.profile
            .resistance_notes
            .insert(item.id.clone(), note.clone());
        if let Some(enabled) = act {
            self.store.act(Action::SetResistance {
                item_id: item.id.clone(),
                enabled,
                note,
            });
        }
    }

    fn decision_controls(&mut self, ui: &mut egui::Ui, plan: &Plan) {
        ui.add_space(4.0);
        ui.add(
            egui::TextEdit::singleline(&mut self.profile.notes)
                .hint_text("Note to the patient (required to reject or request changes)")
                .desired_width(f32::INFINITY),
        );
        let busy = self.store.action_busy;
        ui.horizontal(|ui| {
            ui.label(ui::small("Approval lasts:"));
            let label = match self.profile.expiry {
                Expiry::Default => "Default (90 days)".to_string(),
                Expiry::Days(d) => Expiry::PRESETS
                    .iter()
                    .find(|(_, e)| *e == Expiry::Days(d))
                    .map_or_else(|| format!("{d} days"), |(l, _)| (*l).to_string()),
            };
            egui::ComboBox::from_id_salt(("expiry", plan.id.as_str()))
                .selected_text(label)
                .show_ui(ui, |ui| {
                    for (name, choice) in Expiry::PRESETS {
                        ui.selectable_value(&mut self.profile.expiry, choice, name);
                    }
                });
            let mut days = match self.profile.expiry {
                Expiry::Days(d) => d,
                Expiry::Default => 90,
            };
            if ui
                .add(
                    egui::DragValue::new(&mut days)
                        .range(1..=MAX_EXPIRY_DAYS)
                        .suffix(" days"),
                )
                .changed()
            {
                self.profile.expiry = Expiry::Days(days);
            }
        });
        ui.horizontal(|ui| {
            let mut decide = None;
            if ui::primary_enabled(ui, !busy, "Approve").clicked() {
                decide = Some(Decision::Approve);
            }
            if ui
                .add_enabled(!busy, egui::Button::new("Request changes"))
                .clicked()
            {
                decide = Some(Decision::RequestChanges);
            }
            if ui.add_enabled(!busy, egui::Button::new("Reject")).clicked() {
                decide = Some(Decision::Reject);
            }
            if let Some(decision) = decide {
                self.store.act(Action::DecidePlan {
                    plan_id: plan.id.clone(),
                    decision,
                    notes: self.profile.notes.clone(),
                    valid_until: self.profile.expiry.ends_at(chrono::Utc::now()),
                });
                if self.store.action_busy {
                    self.profile.notes.clear();
                    // The next plan starts from the default again.
                    self.profile.expiry = Expiry::Default;
                }
            }
        });
    }

    fn profile_records(&mut self, ui: &mut egui::Ui, patient: &Patient) {
        let records = self.store.records_for(&patient.id);
        if records.is_empty() {
            ui.label(ui::muted("No measurements yet."));
        }
        for r in records.iter().take(30) {
            let when = r
                .recorded_at
                .map(|t| {
                    t.with_timezone(&chrono::Local)
                        .format("%d %b %H:%M")
                        .to_string()
                })
                .unwrap_or_default();
            ui.label(format!(
                "{when} · {} · peak {:.0}° · grade {} ({})",
                r.movement.label(),
                r.peak_angle_degrees.unwrap_or(r.angle_degrees),
                format_grade(r.mmt_grade, r.mmt_modifier),
                match r.mmt_source {
                    MmtSource::Physio => "confirmed",
                    MmtSource::Auto => "provisional",
                }
            ));
        }
        ui.add_space(6.0);
        if ui.button("Open full record log").clicked() {
            self.records.overall = false;
            self.screen = Screen::Records;
        }
    }

    fn profile_messages(&mut self, ui: &mut egui::Ui, patient: &Patient) {
        let login = self.store.patient_logins.get(&patient.id).cloned();
        let me = self.auth.identity().map(|i| i.user.id.clone());
        for m in self
            .store
            .messages_for(&patient.id)
            .into_iter()
            .take(50)
            .rev()
        {
            let who = if Some(&m.sender_id) == me.as_ref() {
                "You"
            } else {
                "Patient"
            };
            ui.label(format!("{who}: {}", m.body));
        }
        ui.add_space(6.0);
        let Some(recipient) = login else {
            ui.label(ui::muted(
                "This patient has no login yet, so messages cannot be sent.",
            ));
            return;
        };
        ui.add(
            egui::TextEdit::multiline(&mut self.profile.message)
                .hint_text("Message to the patient")
                .desired_width(f32::INFINITY)
                .desired_rows(2),
        );
        let ready = !self.profile.message.trim().is_empty() && !self.store.action_busy;
        if ui::primary_enabled(ui, ready, "Send").clicked() {
            self.store.act(Action::SendMessage {
                client_id: new_id("msg"),
                patient_id: patient.id.clone(),
                recipient_id: recipient,
                body: self.profile.message.clone(),
            });
            self.profile.message.clear();
        }
    }

    /// Plans waiting for a decision and unread notices, on the patient list.
    pub(crate) fn physio_inbox(&mut self, ui: &mut egui::Ui) {
        let pending: Vec<(String, String)> = self
            .store
            .plans
            .iter()
            .filter(|p| p.status == PlanStatus::Pending)
            .filter_map(|p| {
                self.store
                    .patient(&p.patient_id)
                    .map(|pt| (pt.id.clone(), pt.name.clone()))
            })
            .collect();
        let unread: Vec<String> = self
            .store
            .notices
            .iter()
            .filter(|n| !n.read)
            .map(|n| n.id.clone())
            .collect();
        if pending.is_empty() && unread.is_empty() {
            return;
        }
        ui::tinted_card(ui, theme::WARN, |ui| {
            ui::eyebrow(ui, "Needs your attention");
            for (id, name) in &pending {
                ui.horizontal(|ui| {
                    ui.label(format!("Exercise plan waiting for approval: {name}"));
                    if ui.small_button("Review").clicked() {
                        self.select_patient(id, true);
                        self.profile.tab = ProfileTab::Plans;
                    }
                });
            }
            for n in self.store.notices.iter().filter(|n| !n.read).take(5) {
                ui.label(ui::small(format!("• {}", n.body)));
            }
            if !unread.is_empty() && ui.small_button("Mark notices as read").clicked() {
                self.store.act(Action::MarkNoticesRead(unread));
            }
        });
        ui.add_space(8.0);
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn the_expiry_picker_counts_days_from_now_and_leaves_the_default_to_the_database() {
        use super::{Expiry, MAX_EXPIRY_DAYS};
        let now = chrono::Utc::now();
        assert_eq!(Expiry::Default.ends_at(now), None);
        assert_eq!(
            Expiry::Days(14).ends_at(now),
            Some(now + chrono::Duration::days(14))
        );
        // Never zero days (the database needs an end after the start) and never past the limit.
        assert_eq!(
            Expiry::Days(0).ends_at(now),
            Some(now + chrono::Duration::days(1))
        );
        assert_eq!(
            Expiry::Days(5000).ends_at(now),
            Some(now + chrono::Duration::days(i64::from(MAX_EXPIRY_DAYS)))
        );
        for (_, e) in Expiry::PRESETS {
            assert!(e.ends_at(now).is_none_or(|t| t > now));
        }
    }

    use super::*;
    use crate::clinical::{Anthropometrics, Side};
    use crate::model::SOURCE_DESKTOP;

    fn rec(movement: Movement, grade: u8, source: MmtSource) -> MeasurementRecord {
        MeasurementRecord {
            id: "r".into(),
            patient_id: "p".into(),
            patient_name: String::new(),
            body_part: String::new(),
            movement,
            side: Some(Side::Right),
            arm: Anthropometrics::default(),
            angle_degrees: 50.0,
            peak_angle_degrees: Some(52.0),
            force_newtons: 0.0,
            torque_nm: None,
            mmt_grade: grade,
            mmt_title: mmt_title(grade).into(),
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
    fn confirming_keeps_the_automatic_estimate_and_marks_the_physio_source() {
        let auto = rec(Movement::ShoulderAbduction, 2, MmtSource::Auto);
        let done = confirmed_copy(&auto, 4, Some(GradeModifier::Plus));
        assert_eq!((done.mmt_grade, done.auto_mmt_grade), (4, Some(2)));
        assert_eq!(done.mmt_source, MmtSource::Physio);
        assert_eq!(done.mmt_modifier, Some(GradeModifier::Plus));
        assert_eq!(done.id, auto.id, "same record, so the upload confirms it");
    }

    #[test]
    fn a_modifier_is_dropped_where_the_protocol_has_none() {
        let auto = rec(Movement::ElbowFlexion, 1, MmtSource::Auto);
        for g in [0, 1, 5] {
            let done = confirmed_copy(&auto, g, Some(GradeModifier::Minus));
            assert_eq!(done.mmt_modifier, None, "grade {g}");
        }
    }

    #[test]
    fn an_already_confirmed_movement_offers_no_second_confirmation() {
        let confirmed = rec(Movement::ElbowFlexion, 3, MmtSource::Physio);
        let auto = rec(Movement::ShoulderAbduction, 2, MmtSource::Auto);
        assert!(unconfirmed(&[&confirmed, &auto], Movement::ElbowFlexion).is_none());
        assert!(unconfirmed(&[&confirmed, &auto], Movement::ShoulderAbduction).is_some());
    }
}
