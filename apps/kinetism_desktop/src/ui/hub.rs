//! Patient hub: Measure, Play, Progress and Record log.

use crate::app::{KinetismApp, MeasureStage, Screen};
use crate::clinical::{Movement, Side};
use crate::game::{best_score, is_unlocked, streak_days};
use crate::model::{GameLevel, GameSession, UNLOCK_SCORE_PERCENT};
use crate::supabase::plans::Plan;
use crate::theme;
use crate::ui::summary::rounds_on;
use crate::ui::welcome::{exercise_name, mode_name};
use crate::ui::{self, card};
use chrono::NaiveDate;
use eframe::egui::{self, RichText};

/// One exercise of the approved plan, as the patient's hub shows it.
#[derive(Debug, Clone, PartialEq)]
pub struct PlanLine {
    pub text: String,
    pub done_today: bool,
}

/// The approved plan's exercises with the patient's best score on each and
/// whether it was played today. Only these can be started by a patient.
pub fn plan_lines(plan: &Plan, games: &[&GameSession], today: NaiveDate) -> Vec<PlanLine> {
    let todays = rounds_on(games, today);
    plan.items
        .iter()
        .map(|item| {
            let level = GameLevel::from_key(&item.exercise_key);
            let best = level.and_then(|l| best_score(games, l));
            let done_today = level.is_some_and(|l| todays.iter().any(|g| g.level == l));
            PlanLine {
                text: format!(
                    "{} · {} · {} reps · {}",
                    exercise_name(&item.exercise_key),
                    mode_name(&item.assistance_mode),
                    item.reps.unwrap_or(0),
                    best.map_or("not played yet".to_string(), |b| format!("best {b:.0}%"))
                ),
                done_today,
            }
        })
        .collect()
}

impl KinetismApp {
    pub(crate) fn hub_screen(&mut self, ui: &mut egui::Ui) {
        let Some(patient) = self.current_patient() else {
            self.screen = Screen::Patients;
            return;
        };
        ui::eyebrow(ui, "Step 2 · Patient");
        ui.horizontal(|ui| {
            ui::title(ui, &patient.name);
            ui.add_space(12.0);
            ui.label(ui::muted(format!("ID {}", patient.code)));
            ui.add_space(12.0);
            ui.label("Affected side:");
            let mut side = patient.affected_side.unwrap_or(self.side());
            let before = side;
            ui.selectable_value(&mut side, Side::Left, "Left");
            ui.selectable_value(&mut side, Side::Right, "Right");
            if side != before {
                let mut updated = patient.clone();
                updated.affected_side = Some(side);
                updated.updated_at = Some(chrono::Utc::now());
                self.store.upsert_patient(updated);
                self.set_side(side);
            }
        });
        ui.add_space(6.0);

        let games = self.store.games_for(&patient.id);
        let streak = streak_days(&games, chrono::Local::now().date_naive());
        let records = self.store.records_for(&patient.id);
        let shoulder = records
            .iter()
            .find(|r| r.movement == Movement::ShoulderAbduction)
            .map(|r| r.mmt_grade);
        let elbow = records
            .iter()
            .find(|r| r.movement == Movement::ElbowFlexion)
            .map(|r| r.mmt_grade);
        let unlock = self.store.settings.physio_unlock_all;
        // A patient account's hub follows the approved plan, not the score chain.
        let patient_account = self.is_patient_account();
        let plan: Option<Plan> = self
            .store
            .plans_for(&patient.id)
            .into_iter()
            .find(|p| p.is_playable(chrono::Utc::now()))
            .cloned();
        let plan_lines = plan
            .as_ref()
            .map(|p| plan_lines(p, &games, chrono::Local::now().date_naive()))
            .unwrap_or_default();
        let level_status: Vec<(GameLevel, bool, Option<f64>)> = GameLevel::ALL
            .into_iter()
            .map(|l| (l, is_unlocked(&games, l, unlock), best_score(&games, l)))
            .collect();
        let record_count = records.len();
        drop(records);
        drop(games);

        ui.horizontal_wrapped(|ui| {
            ui::grade_badge(ui, shoulder, "Shoulder abduction MMT");
            ui::grade_badge(ui, elbow, "Elbow flexion MMT");
            ui::chip(
                ui,
                &format!("🔥 {streak}-day game streak"),
                if streak > 0 {
                    theme::WARN
                } else {
                    theme::FAINT
                },
            );
        });
        ui.add_space(10.0);

        let level_line: String = level_status
            .iter()
            .map(|(l, unlocked, best)| {
                format!(
                    "{} {} {}",
                    if *unlocked { "🔓" } else { "🔒" },
                    l.short(),
                    best.map_or("-".into(), |b| format!("{b:.0}%"))
                )
            })
            .collect::<Vec<_>>()
            .join("   ");
        let (play_heading, play_body, play_enabled) = if patient_account {
            if plan_lines.is_empty() {
                (
                    "Today's exercises",
                    "No approved plan yet. Your physiotherapist must approve one before you can play.".to_string(),
                    false,
                )
            } else {
                let done = plan_lines.iter().filter(|l| l.done_today).count();
                let list: Vec<String> = plan_lines
                    .iter()
                    .map(|l| format!("{} {}", if l.done_today { "✔" } else { "•" }, l.text))
                    .collect();
                (
                    "Today's exercises",
                    format!(
                        "{done} of {} done today\n{}",
                        plan_lines.len(),
                        list.join("\n")
                    ),
                    true,
                )
            }
        } else {
            (
                "Play: Fruit PNF",
                format!("{level_line}\n{UNLOCK_SCORE_PERCENT:.0}% unlocks the next level."),
                true,
            )
        };
        let mut cards: Vec<(&str, &str, String, &str, bool, bool, Screen)> = vec![
            ("📐", "Measure", "Shoulder abduction or elbow flexion: calibrate, capture angle, load and an MMT suggestion.".into(), "Start measuring", true, true, Screen::Measure),
            ("🍎", play_heading, play_body, "Play", true, play_enabled, Screen::Play),
        ];
        if !patient_account {
            cards.push(("🧊", "3D arm and fruit", "See both arm segments in 3D with forearm rotation, and play the 3D PNF fruit game. Practice only, nothing is saved.".into(), "Open 3D view", false, true, Screen::Lab3d));
        }
        cards.push((
            "💪",
            "Progress on muscle",
            "Body map, daily MMT level, MMT and game trends with next-goal guidance.".into(),
            "View progress",
            false,
            true,
            Screen::Progress,
        ));
        cards.push((
            "🗂",
            "Record log",
            format!("{record_count} measurement records for this patient, plus game sessions."),
            "Open record log",
            false,
            true,
            Screen::Records,
        ));
        let per_row = if ui.available_width() > 1100.0 { 4 } else { 2 };
        let mut go: Option<Screen> = None;
        for row in cards.chunks(per_row) {
            ui.columns(per_row, |cols| {
                for ((icon, heading, body, button, primary, enabled, target), ui) in
                    row.iter().zip(cols.iter_mut())
                {
                    card(ui, |ui| {
                        ui.set_min_height(190.0);
                        ui.label(RichText::new(*icon).size(30.0));
                        ui.label(RichText::new(*heading).size(20.0).strong());
                        ui.label(ui::muted(body.as_str()));
                        ui.add_space(6.0);
                        let clicked = if *primary {
                            ui::primary_enabled(ui, *enabled, button)
                        } else {
                            ui::secondary(ui, button)
                        }
                        .clicked();
                        if clicked {
                            go = Some(*target);
                        }
                    });
                }
            });
            ui.add_space(12.0);
        }
        if let Some(screen) = go {
            match screen {
                Screen::Measure => {
                    self.measure.stage = MeasureStage::Setup;
                    self.measure.error = None;
                }
                Screen::Records => self.records.overall = false,
                Screen::Play => {
                    self.play.game = None;
                    self.play.result = None;
                }
                _ => {}
            }
            self.screen = screen;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clinical::Side;
    use crate::supabase::plans::{PlanItem, PlanStatus};
    use chrono::{Local, Utc};

    fn plan() -> Plan {
        let item = |id: &str, key: &str, mode: &str| PlanItem {
            id: id.into(),
            exercise_key: key.into(),
            exercise_level: 3,
            assistance_mode: mode.into(),
            reps: Some(8),
            caregiver_required: false,
            caregiver_instructions: String::new(),
            resistance_note: String::new(),
        };
        Plan {
            id: "plan".into(),
            patient_id: "p1".into(),
            version: 1,
            status: PlanStatus::Approved,
            rationale: String::new(),
            decision_notes: String::new(),
            decided_at: None,
            valid_until: None,
            created_at: None,
            items: vec![
                item("a", "pnf_d1", "active"),
                item("b", "antigravity_raise", "supervised_resistance"),
            ],
        }
    }

    fn game(level: GameLevel, score: f64, days_ago: i64) -> GameSession {
        let mut g = crate::game::Game::new(level, Side::Right, None, 5, false, 1).to_session(
            &crate::model::Patient {
                id: "p1".into(),
                name: "P".into(),
                code: "1".into(),
                arm: None,
                affected_side: None,
                updated_at: None,
            },
            Utc::now() - chrono::Duration::days(days_ago),
        );
        g.score_percent = score;
        g
    }

    #[test]
    fn the_hub_lists_only_the_plan_with_best_scores_and_todays_progress() {
        let today = Local::now().date_naive();
        let a = game(GameLevel::PnfD1, 70.0, 0);
        let b = game(GameLevel::PnfD1, 85.0, 3);
        let c = game(GameLevel::PnfD2, 99.0, 0);
        let lines = plan_lines(&plan(), &[&a, &b, &c], today);
        assert_eq!(lines.len(), 2, "PNF D2 is not in the plan");
        assert!(lines[0].text.starts_with("PNF D1 slice"));
        assert!(lines[0].text.contains("best 85%") && lines[0].done_today);
        assert!(lines[1].text.contains("Anti-gravity raise"));
        assert!(lines[1].text.contains("therapist-supervised resistance"));
        assert!(lines[1].text.contains("not played yet") && !lines[1].done_today);
    }
}
