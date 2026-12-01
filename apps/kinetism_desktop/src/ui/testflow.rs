//! Patient test flow: Sensor Setup, then a shoulder abduction test and an
//! elbow flexion test, each with a 3D demonstration.
//!
//! The demonstration is a scripted arm, not the patient's data. Test results
//! are provisional estimates; a physiotherapist confirms the grade.

use super::measure::Attempt;
use crate::app::{KinetismApp, MeasureStage, Screen};
use crate::arm3d::{ArmSkeleton, OrbitCamera, skeleton};
use crate::clinical::{Movement, Side};
use crate::math::Vec3;
use crate::sensor::LinkStats;
use crate::theme;
use crate::ui;
use eframe::egui::{self, RichText, Sense, Vec2};

/// State of the patient test flow.
#[derive(Default)]
pub struct TestState {
    /// Between START TEST and STOP TEST.
    pub running: bool,
    /// The patient reported discomfort and the test stopped.
    pub discomfort: bool,
    /// Time (egui seconds) the current demonstration started.
    pub demo_start: Option<f64>,
    /// Sensor checks failed on the last DONE press.
    pub checks_failed: bool,
    /// A caregiver confirmed they read the instructions.
    pub caregiver_present: bool,
    /// The physiotherapist is present for a supervised-resistance round.
    /// Asked again before each such round.
    pub supervisor_present: bool,
}

/// What the Sensor Setup checks found.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SensorChecks {
    pub connected: bool,
    pub sensor_a: bool,
    pub sensor_b: bool,
}

impl SensorChecks {
    pub fn all_ok(self) -> bool {
        self.connected && self.sensor_a && self.sensor_b
    }
}

/// Sensor A is the upper-arm (master) sensor, Sensor B the forearm (slave).
/// The simulator feeds both without packets, so it passes by construction;
/// the screen labels it as a simulator, not real sensors.
pub fn sensor_checks(simulated: bool, live: bool, stats: &LinkStats) -> SensorChecks {
    if simulated {
        return SensorChecks {
            connected: live,
            sensor_a: live,
            sensor_b: live,
        };
    }
    SensorChecks {
        connected: live,
        sensor_a: live && stats.packets > 0 && stats.upper_present,
        sensor_b: live && stats.packets > 0 && stats.forearm_present,
    }
}

const DEMO_SECONDS: f64 = 6.0;

/// Demonstration angle `seconds` into the replay: up and back down once, then
/// at rest.
pub fn demo_angle(movement: Movement, seconds: f64) -> f64 {
    let top = match movement {
        Movement::ShoulderAbduction => 90.0,
        Movement::ElbowFlexion => 120.0,
    };
    if !(0.0..DEMO_SECONDS).contains(&seconds) {
        return 0.0;
    }
    let half = DEMO_SECONDS / 2.0;
    let p = if seconds < half {
        seconds / half
    } else {
        (DEMO_SECONDS - seconds) / half
    };
    // Smooth start and stop.
    top * p * p * (3.0 - 2.0 * p)
}

/// The scripted arm at `angle_deg` of the movement.
pub fn demo_skeleton(movement: Movement, side: Side, angle_deg: f64) -> ArmSkeleton {
    let a = angle_deg.to_radians();
    match movement {
        // The arm lifts out to the patient's side.
        Movement::ShoulderAbduction => {
            let dir = Vec3::new(side.sign() * a.sin(), 0.0, -a.cos());
            skeleton(dir, Some(dir), Some(0.0), side)
        }
        // The upper arm hangs; the forearm bends forward and up.
        Movement::ElbowFlexion => {
            let fore = Vec3::new(0.0, a.sin(), -a.cos());
            skeleton(Vec3::DOWN, Some(fore), Some(0.0), side)
        }
    }
}

fn instructions(movement: Movement) -> &'static str {
    match movement {
        Movement::ShoulderAbduction => {
            "Sit upright. Keep your elbow straight and slowly lift your arm out to the side, as high as is comfortable. Then lower it slowly."
        }
        Movement::ElbowFlexion => {
            "Sit upright with your upper arm resting by your side. Slowly bend your elbow to bring your hand up toward your shoulder. Then lower it slowly."
        }
    }
}

impl KinetismApp {
    pub(crate) fn sensors_screen(&mut self, ui: &mut egui::Ui) {
        let stats = self.sensor.stats();
        let live = self.sensor.state().is_live();
        let simulated = self.simulated();
        let checks = sensor_checks(simulated, live, &stats);
        ui::eyebrow(ui, "Step 1 · Sensor setup");
        ui::title(ui, "Put on the sensors");
        if simulated {
            ui::chip(
                ui,
                "SIMULATOR: not real sensors, results are practice only",
                theme::WARN,
            );
        }
        ui.add_space(6.0);
        ui.horizontal_top(|ui| {
            let (response, painter) = ui.allocate_painter(Vec2::new(380.0, 360.0), Sense::hover());
            let neutral = crate::arm3d::neutral_skeleton(self.side());
            let camera = OrbitCamera {
                target: Vec3::new(0.0, 0.0, -0.4),
                ..OrbitCamera::default()
            };
            self.paint_demo_arm(
                &painter,
                response.rect,
                camera,
                &neutral,
                Some([checks.sensor_a, checks.sensor_b]),
            );
            ui.vertical(|ui| {
                ui::card(ui, |ui| {
                    ui.set_min_width(420.0);
                    ui.label(RichText::new("Where they go").strong());
                    ui.label("Sensor A: on the outside of the upper arm, midway between shoulder and elbow.");
                    ui.label("Sensor B: on the back of the forearm, midway between elbow and wrist.");
                    ui.label(ui::muted(
                        "A caregiver can help. Straps should be snug, not tight. Seat the patient upright.",
                    ));
                });
                ui.add_space(8.0);
                ui::card(ui, |ui| {
                    ui.set_min_width(420.0);
                    ui.label(RichText::new("Checks").strong());
                    for (ok, text) in [
                        (checks.connected, "Receiver connected and sending"),
                        (checks.sensor_a, "Sensor A (upper arm) reporting"),
                        (checks.sensor_b, "Sensor B (forearm) reporting"),
                    ] {
                        let (mark, colour) = if ok {
                            ("✓", theme::GOOD)
                        } else {
                            ("•", theme::MUTED)
                        };
                        ui.label(RichText::new(format!("{mark} {text}")).color(colour));
                    }
                    if self.measure.test.checks_failed && !checks.all_ok() {
                        ui.add_space(4.0);
                        ui.label(
                            RichText::new(
                                "Not ready. Connect the sensor (top right) and check that both sensors are on.",
                            )
                            .color(theme::WARN),
                        );
                    }
                });
            });
        });
        ui.add_space(10.0);
        if ui::primary(ui, "DONE").clicked() {
            if checks.all_ok() {
                self.measure.test.checks_failed = false;
                self.measure.movement = Movement::ShoulderAbduction;
                self.measure.stage = MeasureStage::Setup;
            } else {
                self.measure.test.checks_failed = true;
            }
        }
    }

    /// The patient's live test screen. `attempt` is built from the live pose.
    pub(super) fn patient_test(&mut self, ui: &mut egui::Ui, attempt: &Attempt) {
        let movement = attempt.movement;
        let number = if movement == Movement::ShoulderAbduction {
            1
        } else {
            2
        };
        let now = ui.input(|i| i.time);
        let start = *self.measure.test.demo_start.get_or_insert(now);
        let side = self.side();
        let stale = !self.tracker.has_live_data();
        let blocked =
            stale || (movement == Movement::ElbowFlexion && self.tracker.forearm_missing());
        let running = self.measure.test.running;
        let practice = self.practice_only();

        ui::eyebrow(ui, &format!("Test {number} of 2"));
        ui::title(ui, movement.label());
        ui.label(ui::muted(instructions(movement)));
        ui.add_space(6.0);
        if blocked {
            ui::tinted_card(ui, theme::WARN, |ui| {
                ui.label(
                    RichText::new(
                        "No live data from the sensors. Check that both are on and connected.",
                    )
                    .color(theme::WARN),
                );
            });
        }
        let mut start_test = false;
        let mut stop_test = false;
        let mut discomfort = false;
        let mut replay = false;
        ui.horizontal_top(|ui| {
            let (response, painter) = ui.allocate_painter(Vec2::new(400.0, 340.0), Sense::hover());
            let angle = demo_angle(movement, now - start);
            let demo = demo_skeleton(movement, side, angle);
            let camera = match movement {
                Movement::ShoulderAbduction => OrbitCamera {
                    target: Vec3::new(0.0, 0.0, -0.4),
                    ..OrbitCamera::behind()
                },
                Movement::ElbowFlexion => OrbitCamera {
                    target: Vec3::new(0.0, 0.2, -0.3),
                    ..OrbitCamera::default()
                },
            };
            self.paint_demo_arm(&painter, response.rect, camera, &demo, None);
            painter.text(
                response.rect.left_top() + Vec2::new(10.0, 8.0),
                egui::Align2::LEFT_TOP,
                "Demonstration",
                egui::FontId::proportional(13.0),
                theme::MUTED,
            );
            if now - start < DEMO_SECONDS {
                ui.ctx().request_repaint();
            }
            ui.vertical(|ui| {
                ui::card(ui, |ui| {
                    ui.set_min_width(380.0);
                    ui::metric(
                        ui,
                        "Your arm now",
                        &format!("{:.0}°", attempt.angle),
                        theme::ACCENT,
                    );
                    if running {
                        ui::metric(
                            ui,
                            "Highest so far",
                            &format!("{:.0}°", attempt.peak),
                            theme::TEXT,
                        );
                        ui.label(ui::small(
                            "Test running. Move slowly, then press STOP TEST.",
                        ));
                    }
                    if practice {
                        ui.label(
                            RichText::new("Simulator: practice only, not saved").color(theme::WARN),
                        );
                    }
                    if self.measure.test.discomfort {
                        ui.add_space(4.0);
                        ui.label(
                            RichText::new(
                                "Test stopped. Rest, and tell your physiotherapist or caregiver about the discomfort. Nothing was saved.",
                            )
                            .color(theme::WARN),
                        );
                    }
                });
                ui.add_space(8.0);
                ui.horizontal_wrapped(|ui| {
                    if ui::secondary(ui, "REPLAY DEMONSTRATION").clicked() {
                        replay = true;
                    }
                    if running {
                        if ui::primary(ui, "STOP TEST").clicked() {
                            stop_test = true;
                        }
                    } else if ui::primary_enabled(ui, !blocked, "START TEST").clicked() {
                        start_test = true;
                    }
                });
                ui.add_space(6.0);
                if ui::secondary(ui, "I feel discomfort: stop").clicked() {
                    discomfort = true;
                }
            });
        });
        if replay {
            self.measure.test.demo_start = Some(now);
        }
        if start_test {
            self.tracker.reset_peaks();
            self.measure.test.running = true;
            self.measure.test.discomfort = false;
        }
        if discomfort {
            self.measure.test.running = false;
            self.measure.test.discomfort = true;
            self.tracker.reset_peaks();
        }
        if stop_test {
            self.finish_test(attempt);
        }
    }

    /// STOP TEST: save the attempt, then go to the next test or the results.
    fn finish_test(&mut self, attempt: &Attempt) {
        self.measure.test.running = false;
        if attempt.peak < 5.0 {
            self.toast("No movement was detected. Try the test again.", true);
            self.tracker.reset_peaks();
            return;
        }
        if self.practice_only() {
            self.toast("Simulator practice: nothing was saved.", false);
        } else {
            self.record_attempt(attempt);
        }
        self.advance_test();
    }

    /// Shoulder test, then elbow test, then the results.
    pub(crate) fn advance_test(&mut self) {
        self.measure.test = TestState::default();
        self.tracker.reset_peaks();
        match self.measure.movement {
            Movement::ShoulderAbduction => {
                self.measure.movement = Movement::ElbowFlexion;
                self.measure.stage = MeasureStage::Live;
            }
            Movement::ElbowFlexion => {
                self.measure.movement = Movement::ShoulderAbduction;
                self.screen = Screen::Results;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stats(packets: u64, upper: bool, forearm: bool) -> LinkStats {
        LinkStats {
            packets,
            upper_present: upper,
            forearm_present: forearm,
            ..LinkStats::default()
        }
    }

    #[test]
    fn real_sensors_pass_only_when_both_report() {
        assert!(sensor_checks(false, true, &stats(50, true, true)).all_ok());
        let no_forearm = sensor_checks(false, true, &stats(50, true, false));
        assert!(no_forearm.sensor_a && !no_forearm.sensor_b && !no_forearm.all_ok());
        let no_upper = sensor_checks(false, true, &stats(50, false, true));
        assert!(!no_upper.sensor_a && no_upper.sensor_b);
        // Connected but nothing received yet.
        assert!(!sensor_checks(false, true, &stats(0, false, false)).all_ok());
        // Not connected.
        assert!(!sensor_checks(false, false, &stats(50, true, true)).connected);
    }

    #[test]
    fn the_simulator_passes_only_while_it_is_running() {
        assert!(sensor_checks(true, true, &LinkStats::default()).all_ok());
        assert!(!sensor_checks(true, false, &LinkStats::default()).all_ok());
    }

    #[test]
    fn the_demonstration_rises_falls_and_rests() {
        for m in Movement::ALL {
            assert_eq!(demo_angle(m, 0.0), 0.0);
            let top = demo_angle(m, DEMO_SECONDS / 2.0);
            assert!(top > 85.0, "{m:?} {top}");
            assert!(demo_angle(m, 1.0) < top && demo_angle(m, 5.0) < top);
            assert_eq!(demo_angle(m, DEMO_SECONDS + 1.0), 0.0);
            assert_eq!(demo_angle(m, -1.0), 0.0);
        }
    }

    #[test]
    fn the_shoulder_demo_lifts_to_the_side_of_the_chosen_arm() {
        for side in [Side::Left, Side::Right] {
            let sk = demo_skeleton(Movement::ShoulderAbduction, side, 90.0);
            assert!(sk.upper_dir.x * side.sign() > 0.99, "{side:?}");
            assert!(sk.upper_dir.z.abs() < 0.01);
            let rest = demo_skeleton(Movement::ShoulderAbduction, side, 0.0);
            assert!(rest.upper_dir.z < -0.99);
        }
    }

    #[test]
    fn the_elbow_demo_bends_the_forearm_forward_with_the_upper_arm_still() {
        let sk = demo_skeleton(Movement::ElbowFlexion, Side::Right, 90.0);
        assert!(sk.forearm_dir.y > 0.99);
        assert!(sk.upper_dir.z < -0.99, "the upper arm stays down");
    }
}
