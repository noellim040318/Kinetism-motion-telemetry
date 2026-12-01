//! Caregiver instructions, shown after a physiotherapist approves a plan and
//! before the exercises open. The guidance is general safety text per
//! assistance mode; the physiotherapist's own notes come first.

use crate::app::{KinetismApp, Screen};
use crate::theme;
use crate::ui;
use eframe::egui::{self, RichText};

/// Heading and general steps for an assistance mode.
pub fn mode_guidance(mode: &str) -> (&'static str, &'static [&'static str]) {
    match mode {
        "passive" => (
            "PASSIVE",
            &[
                "The caregiver moves the arm. The patient does not need to push.",
                "Move slowly and smoothly, within the range that is comfortable.",
                "Support the arm at the elbow and wrist the whole time.",
                "Stop at once if the patient reports pain or you feel the arm resist.",
            ],
        ),
        "active_assisted" => (
            "ACTIVE-ASSISTED",
            &[
                "The patient starts the movement. The caregiver helps only as much as needed.",
                "Support the weight of the arm and guide the path.",
                "Let the patient do as much as they can. Do not force the last part of the range.",
                "Stop at once if the patient reports pain.",
            ],
        ),
        "active" => (
            "ACTIVE",
            &[
                "The patient moves the arm alone. The caregiver stays nearby.",
                "Check that the patient is seated upright and comfortable.",
                "Stop the exercise if the patient reports pain or becomes tired.",
            ],
        ),
        "supervised_resistance" => (
            "THERAPIST-SUPERVISED RESISTANCE",
            &[
                "Only do this with the physiotherapist present.",
                "The physiotherapist decides and applies any resistance. Do not add resistance yourself.",
                "Stop at once if the patient reports pain.",
            ],
        ),
        _ => ("UNSPECIFIED", &["Ask your physiotherapist how to help."]),
    }
}

impl KinetismApp {
    pub(crate) fn caregiver_screen(&mut self, ui: &mut egui::Ui) {
        let Some(patient) = self.current_patient() else {
            self.screen = Screen::Welcome;
            return;
        };
        let now = chrono::Utc::now();
        let plan = self
            .store
            .plans_for(&patient.id)
            .first()
            .map(|p| (*p).clone())
            .filter(|p| p.is_playable(now));
        ui::eyebrow(ui, "Before you start");
        ui::title(ui, "Caregiver instructions");
        let Some(plan) = plan else {
            ui.label(ui::muted(
                "There is no approved exercise plan. Your physiotherapist must approve a plan first.",
            ));
            if ui::secondary(ui, "Back to my plan").clicked() {
                self.screen = Screen::Approval;
            }
            return;
        };
        ui.label(ui::muted(
            "Read this with the person helping. Never add weights or straps to the sensors.",
        ));
        ui.add_space(6.0);
        for item in &plan.items {
            let (heading, steps) = mode_guidance(&item.assistance_mode);
            ui::card(ui, |ui| {
                ui::chip(ui, heading, theme::ACCENT);
                ui.label(
                    RichText::new(match item.exercise_key.as_str() {
                        "pnf_d1" => "PNF D1 slice",
                        "pnf_d2" => "PNF D2 slice",
                        "tabletop_slide" => "Tabletop sliding",
                        "supine_lift" => "Supine lift",
                        "isometric_hold" => "Isometric hold",
                        "antigravity_raise" => "Anti-gravity raise",
                        "functional_reach" => "Functional reach",
                        _ => "Exercise",
                    })
                    .strong(),
                );
                if !item.resistance_note.is_empty() {
                    ui.label(format!(
                        "Resistance, set by your physiotherapist: {}",
                        item.resistance_note
                    ));
                }
                if !item.caregiver_instructions.is_empty() {
                    ui.label(format!(
                        "From your physiotherapist: {}",
                        item.caregiver_instructions
                    ));
                }
                for step in steps {
                    ui.label(format!("• {step}"));
                }
            });
            ui.add_space(6.0);
        }
        let resistance = plan
            .items
            .iter()
            .any(|i| i.assistance_mode == "supervised_resistance");
        if resistance {
            ui::card(ui, |ui| {
                ui::chip(ui, "RESISTANCE VARIANT", theme::WARN);
                ui.label(
                    "Some exercises have resistance. Only the physiotherapist applies it, and only while they are here. The app does not measure or set any force.",
                );
                let mut here = self.measure.test.supervisor_present;
                ui.checkbox(
                    &mut here,
                    "My physiotherapist is here for the resistance exercises",
                );
                self.measure.test.supervisor_present = here;
            });
            ui.add_space(6.0);
        }
        let needs_caregiver = plan.items.iter().any(|i| i.caregiver_required);
        let mut present = self.measure.test.caregiver_present;
        if needs_caregiver {
            ui.checkbox(
                &mut present,
                "A caregiver is here and has read these instructions",
            );
            self.measure.test.caregiver_present = present;
        }
        ui.add_space(8.0);
        let ready = !needs_caregiver || present;
        if ui::primary_enabled(ui, ready, "CAREGIVER READY").clicked() {
            self.screen = Screen::Hub;
        }
        if !ready {
            ui.label(ui::small("Tick the box above to continue."));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MODES: [&str; 4] = [
        "passive",
        "active_assisted",
        "active",
        "supervised_resistance",
    ];

    #[test]
    fn every_mode_has_its_own_heading_and_steps() {
        let headings: Vec<_> = MODES.iter().map(|m| mode_guidance(m).0).collect();
        assert_eq!(
            headings,
            [
                "PASSIVE",
                "ACTIVE-ASSISTED",
                "ACTIVE",
                "THERAPIST-SUPERVISED RESISTANCE"
            ]
        );
        for m in MODES {
            let (_, steps) = mode_guidance(m);
            assert!(!steps.is_empty());
            assert!(
                steps.iter().any(|s| s.contains("pain")),
                "{m} says when to stop"
            );
        }
    }

    #[test]
    fn resistance_needs_the_therapist_and_no_mode_tells_anyone_to_add_load() {
        let (_, steps) = mode_guidance("supervised_resistance");
        assert!(steps.iter().any(|s| s.contains("physiotherapist present")));
        for m in MODES {
            for s in mode_guidance(m).1 {
                let s = s.to_lowercase();
                assert!(!s.contains("add weight") && !s.contains("kg"), "{m}: {s}");
            }
        }
    }

    #[test]
    fn an_unknown_mode_sends_the_caregiver_to_the_physiotherapist() {
        assert_eq!(mode_guidance("mystery").0, "UNSPECIFIED");
    }
}
