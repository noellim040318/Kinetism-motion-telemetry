//! Session summary: the rounds a patient played today, how each was scored and
//! whether it has reached the database. Scores count targets and fruit, never
//! strength, and no MMT grade comes from here.

use crate::app::{KinetismApp, Screen};
use crate::model::GameSession;
use crate::store::GameUpload;
use crate::theme;
use crate::ui;
use chrono::{DateTime, Local, NaiveDate, Utc};
use eframe::egui::{self, RichText};

/// Totals over one day of rounds.
#[derive(Debug, Clone, PartialEq)]
pub struct SessionTotals {
    pub rounds: usize,
    pub mean_score: f64,
    pub best_score: f64,
    pub minutes: f64,
}

fn local_day(t: DateTime<Utc>) -> NaiveDate {
    t.with_timezone(&Local).date_naive()
}

/// Rounds recorded on `day` (local time), oldest first.
pub fn rounds_on<'a>(games: &[&'a GameSession], day: NaiveDate) -> Vec<&'a GameSession> {
    let mut v: Vec<&GameSession> = games
        .iter()
        .copied()
        .filter(|g| g.recorded_at.is_some_and(|t| local_day(t) == day))
        .collect();
    v.sort_by_key(|g| g.recorded_at);
    v
}

pub fn totals(rounds: &[&GameSession]) -> Option<SessionTotals> {
    if rounds.is_empty() {
        return None;
    }
    let n = rounds.len() as f64;
    Some(SessionTotals {
        rounds: rounds.len(),
        mean_score: rounds.iter().map(|g| g.score_percent).sum::<f64>() / n,
        best_score: rounds.iter().map(|g| g.score_percent).fold(0.0, f64::max),
        minutes: rounds.iter().map(|g| g.duration_seconds).sum::<f64>() / 60.0,
    })
}

/// Plain-words upload state, and whether it is the good state.
pub fn upload_text(u: GameUpload) -> (&'static str, bool) {
    match u {
        GameUpload::Uploaded => ("Uploaded to your physiotherapist", true),
        GameUpload::Waiting => ("Saved here, waiting to upload", false),
        GameUpload::Refused => ("Saved here only: the server did not accept it", false),
        GameUpload::DeviceOnly => ("Saved on this device only", false),
    }
}

impl KinetismApp {
    pub(crate) fn summary_screen(&mut self, ui: &mut egui::Ui) {
        let Some(patient) = self.current_patient() else {
            self.screen = Screen::Welcome;
            return;
        };
        let today = Local::now().date_naive();
        let (rows, summary) = {
            let games = self.store.games_for(&patient.id);
            let rounds = rounds_on(&games, today);
            let rows: Vec<(String, GameUpload, GameSession)> = rounds
                .iter()
                .map(|g| {
                    let when = g
                        .recorded_at
                        .map(|t| t.with_timezone(&Local).format("%H:%M").to_string())
                        .unwrap_or_default();
                    (when, self.store.game_upload(g), (*g).clone())
                })
                .collect();
            (rows, totals(&rounds))
        };

        ui::eyebrow(ui, "Today");
        ui::title(ui, "Session summary");
        let Some(t) = summary else {
            ui.label(ui::muted("No exercise rounds were saved today."));
            if ui::secondary(ui, "Back").clicked() {
                self.screen = Screen::Welcome;
            }
            return;
        };
        ui::card(ui, |ui| {
            ui.horizontal(|ui| {
                ui::chip(ui, &format!("{} rounds", t.rounds), theme::ACCENT);
                ui::chip(ui, &format!("average {:.0}%", t.mean_score), theme::MUTED);
                ui::chip(ui, &format!("best {:.0}%", t.best_score), theme::GOOD);
                ui::chip(ui, &format!("{:.0} min", t.minutes), theme::MUTED);
            });
            ui.label(ui::small(
                "Scores show how many targets or fruit you reached. They are not a strength grade. Your physiotherapist decides your muscle grade.",
            ));
        });
        ui.add_space(6.0);
        for (when, upload, g) in &rows {
            ui::card(ui, |ui| {
                ui.horizontal(|ui| {
                    ui.label(RichText::new(g.level.title()).strong());
                    ui.label(ui::small(when.clone()));
                });
                ui.horizontal(|ui| {
                    ui::stars(ui, g.stars, 18.0);
                    ui.label(format!(
                        "{:.0}% · {} reps ({} clean) · {:.0} s",
                        g.score_percent, g.reps, g.clean_reps, g.duration_seconds
                    ));
                });
                let (text, ok) = upload_text(*upload);
                ui.label(RichText::new(text).color(if ok { theme::GOOD } else { theme::WARN }));
            });
            ui.add_space(4.0);
        }
        ui.add_space(8.0);
        ui.horizontal(|ui| {
            if ui::primary(ui, "Back to my plan").clicked() {
                self.screen = Screen::Welcome;
            }
            if ui::secondary(ui, "More exercises").clicked() {
                self.screen = Screen::Hub;
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clinical::Side;
    use crate::model::GameLevel;

    fn game(id: &str, score: f64, secs: f64, at: DateTime<Utc>) -> GameSession {
        GameSession {
            id: id.into(),
            patient_id: "p1".into(),
            patient_name: "P".into(),
            side: Side::Right,
            level: GameLevel::PnfD1,
            score_percent: score,
            points: 0,
            stars: 1,
            reps: 5,
            clean_reps: 3,
            bombs_hit: 0,
            max_combo: 0,
            accuracy_percent: 0.0,
            completion_percent: 0.0,
            duration_seconds: secs,
            max_elevation_deg: 0.0,
            recorded_at: Some(at),
            source: "test".into(),
            plan_item_id: None,
            assistance_mode: None,
        }
    }

    #[test]
    fn totals_average_the_rounds_and_sum_the_minutes() {
        let now = Utc::now();
        let a = game("a", 60.0, 90.0, now);
        let b = game("b", 80.0, 30.0, now);
        let t = totals(&[&a, &b]).unwrap();
        assert_eq!(t.rounds, 2);
        assert!((t.mean_score - 70.0).abs() < 1e-9);
        assert_eq!(t.best_score, 80.0);
        assert!((t.minutes - 2.0).abs() < 1e-9);
        assert!(totals(&[]).is_none());
    }

    #[test]
    fn only_todays_rounds_are_listed_oldest_first() {
        let now = Utc::now();
        let old = game("old", 50.0, 10.0, now - chrono::Duration::days(2));
        let first = game("first", 50.0, 10.0, now - chrono::Duration::seconds(5));
        let second = game("second", 50.0, 10.0, now);
        let list = rounds_on(&[&second, &old, &first], local_day(now));
        let ids: Vec<_> = list.iter().map(|g| g.id.as_str()).collect();
        assert_eq!(ids, ["first", "second"]);
    }

    #[test]
    fn upload_text_says_plainly_when_a_round_is_not_uploaded() {
        assert!(upload_text(GameUpload::Uploaded).1);
        for u in [
            GameUpload::Waiting,
            GameUpload::Refused,
            GameUpload::DeviceOnly,
        ] {
            assert!(!upload_text(u).1);
        }
    }
}
