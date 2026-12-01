//! MMT results shown to the patient after a test attempt.
//!
//! Three things are shown apart and never merged: the grade confirmed by a
//! physiotherapist, the provisional automatic estimate, and the measured range
//! of motion. "LEVEL UP" appears only when a confirmed grade is higher than the
//! previous confirmed grade for the same movement. An automatic estimate alone
//! never triggers it.

use crate::app::{KinetismApp, MeasureStage, Screen};
use crate::clinical::Movement;
use crate::grading::{GradeModifier, allows_modifier, format_grade};
use crate::model::{MeasurementRecord, MmtSource};
use crate::theme;
use crate::ui;
use eframe::egui::{self, RichText, Vec2};

/// A confirmed grade on a scale that also orders the + and - modifiers.
fn rank(grade: u8, modifier: Option<GradeModifier>) -> i32 {
    let step = match modifier {
        Some(GradeModifier::Plus) if allows_modifier(grade) => 1,
        Some(GradeModifier::Minus) if allows_modifier(grade) => -1,
        _ => 0,
    };
    i32::from(grade) * 3 + step
}

/// The two newest confirmed records of a movement; `records` is newest first.
/// Returns `(previous, latest)` only when the latest confirmed grade is higher.
pub fn level_up<'a>(
    records: &[&'a MeasurementRecord],
    movement: Movement,
) -> Option<(&'a MeasurementRecord, &'a MeasurementRecord)> {
    let mut confirmed = records
        .iter()
        .copied()
        .filter(|r| r.movement == movement && r.mmt_source == MmtSource::Physio);
    let latest = confirmed.next()?;
    let previous = confirmed.next()?;
    (rank(latest.mmt_grade, latest.mmt_modifier) > rank(previous.mmt_grade, previous.mmt_modifier))
        .then_some((previous, latest))
}

impl KinetismApp {
    pub(crate) fn results_screen(&mut self, ui: &mut egui::Ui) {
        let Some(patient) = self.current_patient() else {
            self.screen = Screen::Welcome;
            return;
        };
        let records = self.store.records_for(&patient.id);
        ui::eyebrow(ui, "Your results");
        ui::title(ui, "MMT results");
        ui.label(ui::muted(
            "A grade counts once your physiotherapist confirms it. The automatic estimate is provisional.",
        ));
        ui.add_space(8.0);
        let mut any_level_up = false;
        for movement in Movement::ALL {
            let up = level_up(&records, movement);
            any_level_up |= up.is_some();
            let newest = records.iter().find(|r| r.movement == movement);
            let confirmed = records
                .iter()
                .find(|r| r.movement == movement && r.mmt_source == MmtSource::Physio);
            ui::card(ui, |ui| {
                ui.set_min_size(Vec2::new(640.0, 120.0));
                ui::eyebrow(ui, movement.label());
                match confirmed {
                    Some(r) => {
                        ui.label(
                            RichText::new(format!(
                                "Confirmed grade {} / 5",
                                format_grade(r.mmt_grade, r.mmt_modifier)
                            ))
                            .size(26.0)
                            .strong(),
                        );
                    }
                    None => {
                        ui.label(
                            RichText::new("Not confirmed yet")
                                .size(22.0)
                                .color(theme::MUTED),
                        );
                        ui.label(ui::muted(
                            "Your physiotherapist will review this test and confirm a grade.",
                        ));
                    }
                }
                if let Some((previous, latest)) = up {
                    ui.add_space(4.0);
                    ui::chip(ui, "LEVEL UP!", theme::GOOD);
                    ui.label(ui::small(format!(
                        "Confirmed grade rose from {} to {}.",
                        format_grade(previous.mmt_grade, previous.mmt_modifier),
                        format_grade(latest.mmt_grade, latest.mmt_modifier)
                    )));
                }
                if let Some(r) = newest {
                    ui.add_space(4.0);
                    if r.mmt_source == MmtSource::Auto {
                        ui.label(ui::small(format!(
                            "Provisional estimate from your latest attempt: grade {} (automatic, not confirmed)",
                            r.mmt_grade
                        )));
                    }
                    // Range of motion is its own measurement, apart from the grade.
                    let peak = r.peak_angle_degrees.unwrap_or(r.angle_degrees);
                    ui.label(ui::small(format!(
                        "Range of motion: {peak:.0}° reached (typical range 0-{:.0}°)",
                        movement.normal_range_deg()
                    )));
                    if let Some(t) = r.torque_nm {
                        ui.label(ui::small(format!("Estimated shoulder torque: {t:.1} N·m")));
                    }
                } else {
                    ui.label(ui::muted("No attempt recorded yet."));
                }
            });
            ui.add_space(6.0);
        }
        if !any_level_up {
            ui.label(ui::small(
                "No confirmed improvement yet. Keep going; your physiotherapist decides when you level up.",
            ));
        }
        ui.add_space(10.0);
        ui.horizontal(|ui| {
            if ui::primary(ui, "Continue to my exercise plan").clicked() {
                self.screen = Screen::Approval;
            }
            if ui::secondary(ui, "Test again").clicked() {
                self.measure.stage = MeasureStage::Live;
                self.screen = Screen::Measure;
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clinical::{Anthropometrics, Side};
    use crate::model::SOURCE_DESKTOP;

    fn rec(
        movement: Movement,
        grade: u8,
        modifier: Option<GradeModifier>,
        source: MmtSource,
    ) -> MeasurementRecord {
        MeasurementRecord {
            id: format!("{movement:?}{grade}{modifier:?}{source:?}"),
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
            mmt_modifier: modifier,
            attempt_number: 1,
            elbow_flexion_degrees: None,
            plane_degrees: None,
            recorded_at: None,
            source: SOURCE_DESKTOP.into(),
        }
    }

    const M: Movement = Movement::ElbowFlexion;

    #[test]
    fn a_higher_confirmed_grade_than_the_previous_confirmed_one_is_a_level_up() {
        let new = rec(M, 3, None, MmtSource::Physio);
        let old = rec(M, 2, None, MmtSource::Physio);
        let (prev, latest) = level_up(&[&new, &old], M).unwrap();
        assert_eq!((prev.mmt_grade, latest.mmt_grade), (2, 3));
    }

    #[test]
    fn an_automatic_estimate_never_counts_as_a_level_up() {
        let auto_high = rec(M, 4, None, MmtSource::Auto);
        let confirmed = rec(M, 2, None, MmtSource::Physio);
        assert!(level_up(&[&auto_high, &confirmed], M).is_none());
        let a = rec(M, 4, None, MmtSource::Auto);
        let b = rec(M, 2, None, MmtSource::Auto);
        assert!(level_up(&[&a, &b], M).is_none());
    }

    #[test]
    fn one_confirmed_grade_alone_cannot_level_up() {
        let only = rec(M, 4, None, MmtSource::Physio);
        assert!(level_up(&[&only], M).is_none());
    }

    #[test]
    fn same_or_lower_confirmed_grades_do_not_level_up() {
        let same_a = rec(M, 3, None, MmtSource::Physio);
        let same_b = rec(M, 3, None, MmtSource::Physio);
        assert!(level_up(&[&same_a, &same_b], M).is_none());
        let lower = rec(M, 2, None, MmtSource::Physio);
        let higher = rec(M, 3, None, MmtSource::Physio);
        assert!(level_up(&[&lower, &higher], M).is_none());
    }

    #[test]
    fn a_plus_modifier_counts_and_the_other_movement_is_ignored() {
        let plus = rec(M, 3, Some(GradeModifier::Plus), MmtSource::Physio);
        let plain = rec(M, 3, None, MmtSource::Physio);
        assert!(level_up(&[&plus, &plain], M).is_some());
        assert!(level_up(&[&plus, &plain], Movement::ShoulderAbduction).is_none());
        // A modifier on a grade that cannot carry one adds nothing.
        let odd = rec(M, 5, Some(GradeModifier::Plus), MmtSource::Physio);
        let five = rec(M, 5, None, MmtSource::Physio);
        assert!(level_up(&[&odd, &five], M).is_none());
    }
}
