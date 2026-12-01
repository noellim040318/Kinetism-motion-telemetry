//! Application shell: state, navigation, top/status bars, simulator and demo mode.

use crate::auth::{Auth, Phase, SignedIn};
use crate::clinical::{Anthropometrics, Movement, Muscle, Side};
use crate::game::fx::Fx;
use crate::game::{Game, GameEvent, Mode, Stage};
use crate::model::{GameLevel, GameSession, Patient};
use crate::sensor::udp::LocalIpCache;
use crate::sensor::{LinkState, SensorHub, Source};
use crate::sim::{SimDriver, SimInput};
use crate::store::{DataStore, cache_file_name, firestore};
use crate::theme;
use crate::tracker::ArmTracker;
use crate::ui;
use crate::voice::Voice;
use eframe::egui::{self, Align, Color32, Layout, Margin, RichText};
use std::net::IpAddr;
use std::path::PathBuf;
use std::time::Instant;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Screen {
    Profile,
    Welcome,
    Approval,
    Results,
    Caregiver,
    Summary,
    Messages,
    Patients,
    Hub,
    Measure,
    Play,
    Lab3d,
    Progress,
    Records,
}

#[derive(Default)]
pub struct PatientsState {
    pub search: String,
    pub creating: bool,
    pub name: String,
    pub code: String,
    pub side: Side,
    pub error: Option<String>,
    /// A patient was just created online: open it once it appears in the list.
    pub open_code: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MeasureStage {
    /// Patient sensor setup (before the arm form).
    Sensors,
    Setup,
    Calibrate,
    Live,
}

pub struct MeasureState {
    pub movement: Movement,
    pub stage: MeasureStage,
    pub bicep: String,
    pub forearm: String,
    pub length: String,
    pub error: Option<String>,
    pub last_record: Option<String>,
    pub test: crate::ui::testflow::TestState,
}

impl MeasureState {
    /// Fill the arm-size form.
    pub fn show_arm(&mut self, arm: Anthropometrics) {
        self.bicep = format!("{:.1}", arm.bicep_cm);
        self.forearm = format!("{:.1}", arm.forearm_cm);
        self.length = format!("{:.1}", arm.arm_length_cm);
    }

    /// The sizes in the form, when all three are numbers.
    pub fn typed_arm(&self) -> Option<Anthropometrics> {
        let parse = |s: &str| s.trim().parse::<f64>().ok();
        Some(Anthropometrics {
            bicep_cm: parse(&self.bicep)?,
            forearm_cm: parse(&self.forearm)?,
            arm_length_cm: parse(&self.length)?,
        })
    }
}

pub struct PlayState {
    pub level: GameLevel,
    pub game: Option<Game>,
    pub fx: Fx,
    pub result: Option<GameSession>,
    pub unlocked: Option<GameLevel>,
    pub paused: bool,
    /// The approved plan item the current round is played against.
    pub plan_item: Option<crate::supabase::plans::PlanItem>,
    pub bombs: bool,
    /// Levels 1-2 use the 3D arm and fruit (the 2D game stays available).
    pub view3d: bool,
    /// Simulated 3D round waiting for the forearm neutral and the "Go".
    pub pending_scenario: Option<(crate::scenarios::Scenario, crate::pnf3d::PnfConfig)>,
    /// Physiotherapist setting: also assess forearm rotation in 3D rounds.
    pub assess_rotation: bool,
    /// The rotation target for that assessment (the physiotherapist's, per patient).
    pub rotation_rule: crate::pnf3d::RotationRule,
    /// Simulator practice in a reach round: the pose it is moving toward (for
    /// the target index of the level) and the pose it is in now.
    pub reach_goal: Option<(GameLevel, usize, crate::armpose::JointPose)>,
    pub reach_pose: crate::armpose::JointPose,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Audience {
    Patient,
    Physio,
}

pub struct ProgressState {
    pub audience: Audience,
    pub muscle: Muscle,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RecordsTab {
    Measurements,
    Games,
}

pub struct RecordsState {
    pub search: String,
    pub overall: bool,
    pub tab: RecordsTab,
}

pub struct Toast {
    pub text: String,
    pub at: Instant,
    pub error: bool,
}

pub struct Demo {
    pub scenario: String,
    pub screenshot: Option<PathBuf>,
    pub started: Instant,
    pub delay: f64,
    pub requested: bool,
    pub clock: f64,
    pub cal_timer: f64,
}

pub struct KinetismApp {
    _runtime: tokio::runtime::Runtime,
    pub store: DataStore,
    pub sensor: SensorHub,
    pub tracker: ArmTracker,
    pub sim: SimDriver,
    pub voice: Voice,
    pub screen: Screen,
    pub patients: PatientsState,
    pub measure: MeasureState,
    pub play: PlayState,
    pub progress: ProgressState,
    pub records: RecordsState,
    pub lab: crate::ui::lab3d::LabState,
    pub toast: Option<Toast>,
    pub demo: Option<Demo>,
    pub project: Option<String>,
    pub auth: Auth,
    pub profile: crate::ui::physio::ProfileState,
    pub inbox: crate::ui::messages::InboxState,
    /// A signed-in patient was taken to their own home screen.
    routed: bool,
    /// Wi-Fi board seen last; another one means a new calibration.
    wifi_sender: Option<IpAddr>,
    local_ip: LocalIpCache,
}

fn env(name: &str) -> Option<String> {
    std::env::var(name).ok().filter(|v| !v.trim().is_empty())
}

impl KinetismApp {
    pub fn new(cc: &eframe::CreationContext<'_>, runtime: tokio::runtime::Runtime) -> Self {
        theme::apply(&cc.egui_ctx);
        let demo = env("KINETISM_DEMO").map(|scenario| Demo {
            scenario,
            screenshot: env("KINETISM_SCREENSHOT").map(PathBuf::from),
            started: Instant::now(),
            delay: env("KINETISM_SCREENSHOT_DELAY")
                .and_then(|v| v.parse().ok())
                .unwrap_or(6.0),
            requested: false,
            clock: 0.0,
            cal_timer: 0.0,
        });
        // Demo data is synthetic: never sync it to any shared project.
        let local_only = demo.is_some() || env("KINETISM_OFFLINE").is_some();
        let auth = Auth::new(local_only);
        // Firestore is only the legacy fallback when Supabase is not configured.
        let project = if local_only || !matches!(auth.phase, Phase::LocalOnly) {
            None
        } else {
            Some(
                env("KINETISM_FIREBASE_PROJECT")
                    .unwrap_or_else(|| firestore::DEFAULT_PROJECT_ID.into()),
            )
        };
        let data_dir = if demo.is_some() {
            let dir = std::env::temp_dir().join("kinetism-desktop-demo");
            let _ = std::fs::remove_dir_all(&dir);
            dir
        } else {
            crate::store::data_dir()
        };
        let store = DataStore::open(
            runtime.handle(),
            cc.egui_ctx.clone(),
            project.clone(),
            data_dir.join(cache_file_name(project.as_deref())),
        );
        let udp_port = env("KINETISM_UDP_PORT")
            .and_then(|p| p.parse().ok())
            .unwrap_or(crate::sensor::udp::DEFAULT_PORT);
        let sensor = SensorHub::new(runtime.handle(), cc.egui_ctx.clone(), udp_port);
        let voice = Voice::new(store.settings.voice && demo.is_none());
        let mut app = Self::assemble(runtime, store, sensor, voice, demo, project);
        app.auth = auth;
        let start_source = if app.demo.is_some() || env("KINETISM_SIM").is_some() {
            Some(Source::Simulator)
        } else {
            env("KINETISM_SOURCE").and_then(|s| Source::from_key(&s))
        };
        if let Some(source) = start_source {
            app.switch_source(source);
        }
        if let Some(id) = app.store.settings.selected_patient.clone()
            && app.store.patient(&id).is_some()
        {
            app.select_patient(&id, false);
        }
        if app.demo.is_some() {
            crate::demo::setup(&mut app);
        }
        app
    }

    /// The app in its start state (no patient open, nothing connected).
    fn assemble(
        runtime: tokio::runtime::Runtime,
        store: DataStore,
        sensor: SensorHub,
        voice: Voice,
        demo: Option<Demo>,
        project: Option<String>,
    ) -> Self {
        let side = store.settings.side;
        Self {
            _runtime: runtime,
            tracker: ArmTracker::new(side),
            sim: SimDriver::new(side),
            voice,
            screen: Screen::Patients,
            patients: PatientsState::default(),
            measure: MeasureState {
                movement: Movement::ShoulderAbduction,
                stage: MeasureStage::Setup,
                bicep: String::new(),
                forearm: String::new(),
                length: String::new(),
                error: None,
                last_record: None,
                test: Default::default(),
            },
            play: PlayState {
                level: GameLevel::AppleTrace,
                game: None,
                fx: Fx::default(),
                result: None,
                unlocked: None,
                paused: false,
                plan_item: None,
                bombs: true,
                view3d: true,
                pending_scenario: None,
                assess_rotation: false,
                rotation_rule: crate::pnf3d::RotationRule::placeholder(
                    crate::forearm::RotationDirection::Supination,
                ),
                reach_goal: None,
                reach_pose: crate::armpose::JointPose::REST,
            },
            progress: ProgressState {
                audience: Audience::Physio,
                muscle: Muscle::MiddleDeltoid,
            },
            records: RecordsState {
                search: String::new(),
                overall: false,
                tab: RecordsTab::Measurements,
            },
            lab: crate::ui::lab3d::LabState::new(side),
            toast: None,
            demo,
            project,
            auth: Auth::new(true),
            profile: Default::default(),
            inbox: Default::default(),
            routed: false,
            store,
            sensor,
            wifi_sender: None,
            local_ip: LocalIpCache::default(),
        }
    }

    /// A patient account opens its own record and home screen. The database
    /// only returns that one patient, so there is nothing else to pick.
    fn route_patient(&mut self) {
        if self.routed || self.auth.role() != Some(crate::auth::Role::Patient) {
            return;
        }
        if let Some(id) = self.store.patients.first().map(|p| p.id.clone()) {
            self.select_patient(&id, false);
            self.screen = Screen::Welcome;
            self.routed = true;
        }
    }

    pub(crate) fn is_patient_account(&self) -> bool {
        self.auth.role() == Some(crate::auth::Role::Patient)
    }

    pub(crate) fn runtime_handle(&self) -> tokio::runtime::Handle {
        self._runtime.handle().clone()
    }

    /// Swap in the signed-in user's own cache and start syncing with Supabase.
    /// Every account has its own cache file, so nobody sees another user's data.
    fn on_signed_in(&mut self, signed_in: SignedIn) {
        self.store.save_cache();
        let file = format!(
            "desktop-cache-supabase-{}.json",
            signed_in
                .identity
                .user
                .id
                .replace(|c: char| !c.is_ascii_alphanumeric() && c != '-', "_")
        );
        self.store = DataStore::open_supabase(
            &self.runtime_handle(),
            self.store.context(),
            signed_in.client,
            crate::store::data_dir().join(file),
        );
        self.project = Some("Supabase".into());
        self.routed = false;
        self.screen = Screen::Patients;
    }

    pub fn current_patient(&self) -> Option<Patient> {
        self.store
            .settings
            .selected_patient
            .as_deref()
            .and_then(|id| self.store.patient(id))
            .cloned()
    }

    pub fn side(&self) -> Side {
        self.tracker.side
    }

    pub fn select_patient(&mut self, id: &str, navigate: bool) {
        if self.store.settings.selected_patient.as_deref() != Some(id) {
            self.forget_previous_patient();
        }
        self.store.settings.selected_patient = Some(id.to_string());
        if let Some(p) = self.store.patient(id).cloned() {
            let side = p.affected_side.unwrap_or(self.store.settings.side);
            self.set_side(side);
            self.measure.show_arm(p.arm.unwrap_or_default());
        }
        self.store.save_cache();
        if navigate {
            self.screen = if self.auth.role() == Some(crate::auth::Role::Physiotherapist) {
                Screen::Profile
            } else {
                Screen::Hub
            };
        }
    }

    /// Another patient wears re-strapped sensors: their calibration, last
    /// attempt and game must never carry over to the next patient.
    fn forget_previous_patient(&mut self) {
        self.tracker.recalibrate();
        self.measure.stage = MeasureStage::Setup;
        self.measure.error = None;
        self.measure.last_record = None;
        self.discard_game();
    }

    fn discard_game(&mut self) {
        self.play.game = None;
        self.play.pending_scenario = None;
        self.play.result = None;
        self.play.unlocked = None;
        self.play.paused = false;
    }

    pub fn set_side(&mut self, side: Side) {
        self.tracker.set_side(side);
        self.sim.set_side(side);
        if self.store.settings.side != side {
            self.store.settings.side = side;
            self.store.save_cache();
        }
    }

    pub fn arm(&self) -> Anthropometrics {
        self.measure
            .typed_arm()
            .or_else(|| self.current_patient().and_then(|p| p.arm))
            .unwrap_or_default()
    }

    pub fn toast(&mut self, text: impl Into<String>, error: bool) {
        self.toast = Some(Toast {
            text: text.into(),
            at: Instant::now(),
            error,
        });
    }

    pub fn simulated(&self) -> bool {
        self.sensor.source() == Source::Simulator
    }

    /// Simulator data is never saved as patient data, except in demo mode,
    /// whose throwaway store never syncs.
    pub fn practice_only(&self) -> bool {
        self.simulated() && self.demo.is_none()
    }

    /// Change the sensor input. A different sensor (or mounting) needs a new
    /// calibration. Nothing the simulator produced (pose, peaks, a round)
    /// outlives it, so it can never be saved as the patient's.
    pub fn switch_source(&mut self, source: Source) {
        let leaving_simulator = self.simulated() && source != Source::Simulator;
        match source {
            Source::Bluetooth => self.sensor.connect_bluetooth(),
            Source::Wifi => self.sensor.connect_wifi(),
            Source::Simulator => self.sensor.start_simulation(),
            Source::None => self.sensor.disconnect(),
        }
        self.wifi_sender = None;
        if source != Source::None || leaving_simulator {
            self.tracker.recalibrate();
        }
        if leaving_simulator {
            self.discard_game();
        }
    }

    /// A different Wi-Fi board took over: its mounting and heading are unknown.
    fn note_wifi_sender(&mut self, sender: Option<IpAddr>) {
        let Some(ip) = sender else {
            return;
        };
        if self.wifi_sender.replace(ip).is_some_and(|old| old != ip) {
            self.tracker.recalibrate();
            self.toast(format!("New Wi-Fi sensor {ip}: please recalibrate."), true);
        }
    }

    fn top_bar(&mut self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            let (rect, _) = ui.allocate_exact_size(egui::vec2(30.0, 30.0), egui::Sense::hover());
            let p = ui.painter();
            p.circle_filled(rect.center(), 15.0, theme::ACCENT);
            p.text(
                rect.center(),
                egui::Align2::CENTER_CENTER,
                "K",
                egui::FontId::proportional(18.0),
                theme::BG,
            );
            ui.label(RichText::new("Kinetism").size(20.0).strong());
            ui.label(RichText::new("Desktop").size(20.0).color(theme::MUTED));
            ui.add_space(12.0);
            if self.screen != Screen::Patients && ui.button("← Back").clicked() {
                self.back();
            }
            if let Some(p) = self.current_patient()
                && self.screen != Screen::Patients
            {
                ui::chip(ui, &format!("{} · {}", p.name, p.code), theme::ACCENT);
                ui::chip(ui, &format!("{} arm", self.side().label()), theme::MUTED);
            }
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                let voice_label = if self.voice.enabled {
                    "🔊 Voice"
                } else {
                    "🔇 Voice"
                };
                let voice = ui.selectable_label(self.voice.enabled, voice_label);
                let voice = match &self.voice.error {
                    Some(e) => voice.on_hover_text(format!("Voice unavailable: {e}")),
                    None => voice.on_hover_text("Spoken encouragement (Windows text-to-speech)"),
                };
                if voice.clicked() {
                    self.voice.enabled = !self.voice.enabled;
                    self.store.settings.voice = self.voice.enabled;
                    self.store.save_cache();
                }
                if let Some(identity) = self.auth.identity().cloned() {
                    if ui
                        .button("Sign out")
                        .on_hover_text(format!(
                            "{} ({})",
                            identity.user.email.as_deref().unwrap_or("signed in"),
                            identity.role.label()
                        ))
                        .clicked()
                    {
                        self.sign_out();
                    }
                    ui::chip(ui, identity.role.label(), theme::ACCENT);
                }
            });
        });
        // Sensor and sync status get their own row, wrapping if the window is
        // narrow. Sharing one row with the account controls made the two
        // clusters overlap.
        ui.add_space(4.0);
        ui.horizontal_wrapped(|ui| {
            self.sensor_controls(ui);
            ui.separator();
            self.sync_chip(ui);
        });
    }

    fn sign_out(&mut self) {
        self.store.save_cache();
        let handle = self.runtime_handle();
        self.auth.sign_out(&handle);
        // Nothing of the previous account stays on screen or in memory.
        self.store = DataStore::open(
            &handle,
            self.store.context(),
            None,
            crate::store::data_dir().join(cache_file_name(None)),
        );
        self.project = None;
        self.screen = Screen::Patients;
    }

    fn sync_chip(&mut self, ui: &mut egui::Ui) {
        let status = self.store.status().clone();
        let pending = self.store.pending_count();
        let (text, color) = if !status.enabled {
            ("Local only".to_string(), theme::MUTED)
        } else if let Some(err) = &status.last_error {
            let short: String = err.chars().take(40).collect();
            (format!("⚠ Sync: {short}"), theme::WARN)
        } else if status.loading {
            ("⟳ Syncing…".to_string(), theme::MUTED)
        } else if pending > 0 {
            (format!("⟳ {pending} pending"), theme::WARN)
        } else {
            (
                format!(
                    "☁ Synced {}",
                    status
                        .last_pull
                        .map(|t| t.with_timezone(&chrono::Local).format("%H:%M").to_string())
                        .unwrap_or_default()
                ),
                theme::GOOD,
            )
        };
        let r = ui::chip(ui, &text, color);
        let tip = match &self.project {
            Some(p) if p == "Supabase" => format!(
                "Supabase: patients, assessments and measurements for your account. {pending} upload(s) waiting.{}",
                status
                    .last_error
                    .map(|e| format!("\nLast error: {e}"))
                    .unwrap_or_default()
            ),
            Some(p) => format!(
                "Firestore project {p}: Patients, MeasurementRecords and GameSessions are shared with the phone app. {pending} write(s) waiting.{}",
                status
                    .last_error
                    .map(|e| format!("\nLast error: {e}"))
                    .unwrap_or_default()
            ),
            None => "Firestore sync is off (demo or KINETISM_OFFLINE).".into(),
        };
        if r.on_hover_text(tip).clicked()
            || (status.enabled && ui.small_button("↻").on_hover_text("Sync now").clicked())
        {
            self.store.refresh();
        }
    }

    fn sensor_controls(&mut self, ui: &mut egui::Ui) {
        let state = self.sensor.state();
        let source = self.sensor.source();
        let stats = self.sensor.stats();
        let port = self.sensor.udp_port;
        let mut choice: Option<Source> = None;
        if source == Source::None || state.is_idle() {
            let button =
                egui::Button::new(RichText::new("Connect sensor").strong().color(theme::BG))
                    .fill(theme::ACCENT)
                    .min_size(egui::vec2(0.0, 40.0));
            egui::containers::menu::MenuButton::from_button(button).ui(ui, |ui| {
                ui.set_min_width(300.0);
                if ui
                    .button("Bluetooth · Physio_A pair (upper arm + forearm)")
                    .clicked()
                {
                    choice = Some(Source::Bluetooth);
                    ui.close();
                }
                if ui
                    .button(format!("Wi-Fi · KIN1 sensor, UDP {port} (single IMU)"))
                    .clicked()
                {
                    choice = Some(Source::Wifi);
                    ui.close();
                }
                ui.separator();
                if ui
                    .button("Simulator (no hardware)")
                    .on_hover_text("A virtual arm generates real sensor packets.")
                    .clicked()
                {
                    choice = Some(Source::Simulator);
                    ui.close();
                }
            });
        } else {
            let label = if source == Source::Simulator {
                "Stop simulator"
            } else {
                "Disconnect"
            };
            if ui.button(label).clicked() {
                choice = Some(Source::None);
            }
        }
        let (text, color) = match &state {
            LinkState::Idle => ("Sensor: not connected".to_string(), theme::MUTED),
            LinkState::Scanning => ("Scanning for Physio_A…".to_string(), theme::WARN),
            LinkState::Connecting(n) => (format!("Connecting {n}…"), theme::WARN),
            LinkState::Streaming(n) => match stats.device_rate_hz {
                Some(rate) => (format!("● {n} · {rate:.0} Hz"), theme::GOOD),
                None => (format!("● {n} {:.0} Hz", stats.rate_hz), theme::GOOD),
            },
            LinkState::NoData(n) => (format!("{n} connected · no readings"), theme::WARN),
            LinkState::Reconnecting(m) => (format!("Reconnecting: {m}"), theme::WARN),
            LinkState::Listening(m) => (format!("Wi-Fi: waiting for packets ({m})"), theme::WARN),
            LinkState::Simulated => (
                format!("● Simulator {:.0} Hz", stats.rate_hz),
                theme::ACCENT,
            ),
            LinkState::Error(_) => ("Sensor error".to_string(), theme::ERROR),
        };
        let r = ui::chip(ui, &text, color);
        match &state {
            LinkState::Error(e) => {
                r.on_hover_text(e);
            }
            LinkState::NoData(n) => {
                r.on_hover_text(format!(
                    "{n} accepted the connection but sends no readings: its IMU is not reporting and no forearm data reaches it. \
                     Switch the sensor off and on. If it persists, check the master's serial log for 'BNO1: FAILED' and that the slave LED is solid (synced)."
                ));
            }
            LinkState::Listening(_) => {
                let ip = self
                    .local_ip
                    .get()
                    .map_or("this PC's IP".to_string(), |ip| ip.to_string());
                r.on_hover_text(format!(
                    "No KIN1 packets yet. Check that the Wi-Fi sensor is switched on and joined the same network, \
                     that its UDP_HOST is {ip} (port {port}), and that Windows Firewall allows Kinetism Desktop."
                ));
            }
            _ => {}
        }
        if state.is_busy() {
            ui.spinner();
        }
        if let Some(source) = choice {
            self.switch_source(source);
        }
    }

    fn status_bar(&mut self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            let stats = self.sensor.stats();
            let cal = if self.tracker.is_calibrated() {
                format!("Calibrated · {} arm", self.side().label())
            } else {
                "Not calibrated".into()
            };
            ui.label(ui::small(cal));
            ui.separator();
            let wifi = self.sensor.source() == Source::Wifi;
            let sensors = if stats.packets == 0 {
                "No sensor data yet".to_string()
            } else if wifi {
                format!(
                    "Wi-Fi IMU (upper arm){}{}",
                    stats
                        .battery_percent
                        .map_or(String::new(), |b| format!(" · battery {b}%")),
                    stats
                        .accuracy
                        .map_or(String::new(), |a| format!(" · accuracy {a}/3"))
                )
            } else if !stats.upper_present {
                "Upper-arm IMU (master) not reporting · Forearm ✓ · calibration needs the upper-arm sensor"
                    .to_string()
            } else if stats.forearm_present {
                "Upper arm ✓  Forearm ✓".to_string()
            } else {
                "Upper arm ✓  Forearm sensor missing (shoulder still works)".to_string()
            };
            let sensors = ui.label(ui::small(sensors));
            if wifi {
                sensors.on_hover_text(
                    "One IMU: shoulder abduction and the game work. Elbow flexion needs the two-sensor Bluetooth pair.",
                );
            }
            ui.separator();
            ui.label(ui::small(format!(
                "{} packets · {} invalid",
                stats.packets, stats.invalid_packets
            )));
            if let LinkState::Error(e) = self.sensor.state() {
                ui.separator();
                ui.label(RichText::new(e).size(13.0).color(theme::ERROR));
            }
            if let Some(err) = self.store.cache_error() {
                ui.separator();
                ui.label(RichText::new(err).size(13.0).color(theme::WARN));
            }
            // Right-aligned disclaimer, shortened (full text on hover) when space is tight.
            const FULL: &str = "Prototype · not a clinically validated device · MMT grades are suggestions for physiotherapist review";
            const SHORT: &str = "Prototype · not clinically validated";
            let fits = |ui: &egui::Ui, text: &str| {
                let width = ui
                    .painter()
                    .layout_no_wrap(text.to_string(), egui::FontId::proportional(13.0), theme::MUTED)
                    .size()
                    .x;
                width + 24.0 <= ui.available_width()
            };
            let disclaimer = if fits(ui, FULL) {
                Some(FULL)
            } else if fits(ui, SHORT) {
                Some(SHORT)
            } else {
                None
            };
            if let Some(text) = disclaimer {
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    ui.label(ui::small(text)).on_hover_text(FULL);
                });
            }
        });
    }

    fn back(&mut self) {
        if self.play.game.is_some() && self.screen == Screen::Play {
            self.play.game = None;
            self.play.result = None;
            return;
        }
        self.screen = match self.screen {
            Screen::Welcome => Screen::Welcome,
            Screen::Results => Screen::Measure,
            Screen::Caregiver => Screen::Approval,
            Screen::Summary | Screen::Messages => Screen::Welcome,
            Screen::Profile => Screen::Patients,
            Screen::Hub if self.auth.role() == Some(crate::auth::Role::Physiotherapist) => {
                Screen::Profile
            }
            Screen::Patients | Screen::Hub | Screen::Approval if self.is_patient_account() => {
                Screen::Welcome
            }
            Screen::Patients | Screen::Hub => Screen::Patients,
            Screen::Measure if self.measure.stage == MeasureStage::Sensors => {
                if self.is_patient_account() {
                    Screen::Welcome
                } else {
                    Screen::Hub
                }
            }
            Screen::Measure if self.measure.stage == MeasureStage::Live => {
                self.measure.stage = MeasureStage::Setup;
                Screen::Measure
            }
            _ => Screen::Hub,
        };
    }

    fn simulator_window(&mut self, ctx: &egui::Context) {
        let mut open = true;
        egui::Window::new("Simulator")
            .open(&mut open)
            .default_pos(egui::pos2(24.0, 520.0))
            .resizable(false)
            .collapsible(true)
            .show(ctx, |ui| {
                ui.label(ui::small(
                    "Virtual arm → quaternion packets → same pipeline as Physio_A.",
                ));
                let mouse = matches!(self.sim.input, SimInput::HandTarget(_));
                if mouse {
                    ui.label(
                        RichText::new("Hand follows the mouse over the game.").color(theme::ACCENT),
                    );
                    if ui.button("Use sliders").clicked() {
                        self.sim.input = SimInput::Sliders;
                    }
                } else {
                    ui.add(
                        egui::Slider::new(&mut self.sim.arm.elevation_deg, 0.0..=180.0)
                            .text("Elevation °"),
                    );
                    ui.add(
                        egui::Slider::new(&mut self.sim.arm.plane_deg, -60.0..=120.0)
                            .text("Plane ° (0 side, 90 front)"),
                    );
                    ui.add(
                        egui::Slider::new(&mut self.sim.arm.elbow_deg, 0.0..=150.0)
                            .text("Elbow flexion °"),
                    );
                }
                ui.horizontal(|ui| {
                    if ui.button("Rest pose").clicked() {
                        self.sim.rest_pose();
                    }
                    if ui.button("Forward pose").clicked() {
                        self.sim.forward_pose();
                    }
                });
            });
        if !open {
            self.switch_source(Source::None);
        }
    }

    fn toast_overlay(&mut self, ctx: &egui::Context) {
        let Some(toast) = &self.toast else {
            return;
        };
        if toast.at.elapsed().as_secs_f32() > 4.0 {
            self.toast = None;
            return;
        }
        egui::Area::new(egui::Id::unique("toast"))
            .anchor(egui::Align2::CENTER_BOTTOM, egui::vec2(0.0, -48.0))
            .show(ctx, |ui| {
                let color = if toast.error {
                    theme::ERROR
                } else {
                    theme::ACCENT
                };
                ui::tinted_card(ui, color, |ui| {
                    ui.label(RichText::new(&toast.text).color(theme::TEXT));
                });
            });
        ctx.request_repaint();
    }

    /// Advance the running game from the latest hand position. The game only
    /// follows fresh upper-arm data: during a pause or a gap in the frames the
    /// hand may move unseen, so the stroke restarts instead of slicing across
    /// the gap, and a dropout cannot time out reps and save a low score.
    /// `resumed` says the frames just came back after such a gap, which no app
    /// frame may have seen when it was barely longer than the limit.
    /// A 3D round: the same tracked arm as the 3D view drives the blade, and
    /// collisions are tested in 3D. Without tracking nothing is scored.
    fn update_game_3d(&mut self, dt: f64, resumed: bool, practice: bool, following: bool) {
        // A simulated round starts its movement at "Go", once the forearm neutral is
        // captured: the palm needs it to follow the simulated forearm.
        if let Some((scenario, config)) = self.play.pending_scenario
            && self.tracker.has_rotation_calibration()
            && self
                .play
                .game
                .as_ref()
                .is_some_and(|g| g.stage == Stage::Playing)
        {
            self.sim.start_scenario(scenario, config);
            self.play.pending_scenario = None;
        }
        let elevation = self.tracker.pose.map_or(0.0, |p| p.elevation_deg);
        // The estimated forearm rotation travels with the frame only when this
        // round assesses it; otherwise rotation is shown but never scored.
        let assess = matches!(
            self.play.game.as_ref().map(|g| &g.mode),
            Some(Mode::Pnf3d(r)) if r.config.rotation.is_some()
        );
        let rotation = assess
            .then(|| self.tracker.reliable_rotation_deg())
            .flatten();
        let frame = following
            .then(|| self.tracker.skeleton())
            .flatten()
            .and_then(|sk| crate::pnf3d::Frame::from_skeleton(&sk, rotation));
        self.lab.push_trail(frame.map(|f| f.blade_tip));
        let Some(game) = self.play.game.as_mut() else {
            return;
        };
        game.practice |= practice;
        if game.stage == Stage::Finished {
            return;
        }
        if frame.is_none() || resumed {
            game.interrupt();
        }
        let (events, raw) = game.update_3d(frame, elevation, dt);
        for e in raw {
            self.lab.round_feedback(&e);
        }
        self.handle_game_events(&events);
    }

    /// A reach round (tabletop sliding, supine lift): the shoulder-to-wrist
    /// direction of the tracked arm is compared with the target direction.
    fn update_game_reach(&mut self, dt: f64, resumed: bool, practice: bool, following: bool) {
        let side = self.side();
        let playing = self
            .play
            .game
            .as_ref()
            .is_some_and(|g| g.stage == Stage::Playing);
        // The simulator moves its arm to the current target (practice only).
        if self.simulated() && self.demo.is_none() {
            let level = self.play.level;
            let current = self.play.game.as_ref().and_then(|g| match &g.mode {
                Mode::Reach(r) if playing => r.current().map(|t| (r.index, *t)),
                Mode::Apple3d(a) if playing && a.pause <= 0.0 => {
                    let goal = a.tracer.goal();
                    let index = if a.tracer.started { a.tracer.next } else { 0 };
                    let target = crate::game::reach::Target {
                        dir: goal.normalized().unwrap_or(crate::math::Vec3::DOWN),
                        pos: Some(goal),
                        label: "",
                    };
                    Some((index, target))
                }
                _ => None,
            });
            let goal = match current {
                Some((index, target)) => match self.play.reach_goal {
                    Some((l, i, pose)) if l == level && i == index => pose,
                    _ => {
                        let before = self.play.reach_goal.map(|(_, _, p)| p);
                        let pose = crate::game::reach::solve_pose_near(side, &target, before);
                        self.play.reach_goal = Some((level, index, pose));
                        pose
                    }
                },
                None => crate::armpose::JointPose::REST,
            };
            let step = 70.0 * dt;
            let pose = &mut self.play.reach_pose;
            pose.elevation_deg += (goal.elevation_deg - pose.elevation_deg).clamp(-step, step);
            pose.plane_deg += (goal.plane_deg - pose.plane_deg).clamp(-step, step);
            pose.elbow_deg += (goal.elbow_deg - pose.elbow_deg).clamp(-step, step);
            self.sim.input = SimInput::Sliders;
            self.sim.arm.apply_state(&pose.state(side));
        }
        let elevation = self.tracker.pose.map_or(0.0, |p| p.elevation_deg);
        let hand = following
            .then(|| self.tracker.skeleton())
            .flatten()
            .and_then(|sk| crate::game::reach::Hand::from_wrist(sk.wrist));
        let Some(game) = self.play.game.as_mut() else {
            return;
        };
        game.practice |= practice;
        if game.stage == Stage::Finished {
            return;
        }
        if hand.is_none() || resumed {
            game.interrupt();
        }
        let events = if matches!(game.mode, Mode::Apple3d(_)) {
            game.update_apple_3d(hand, elevation, dt)
        } else {
            game.update_reach(hand, elevation, dt)
        };
        self.handle_game_events(&events);
    }

    fn update_game(&mut self, dt: f64, resumed: bool) {
        self.play.fx.update(dt);
        let practice = self.practice_only();
        let following = !self.play.paused && self.tracker.has_fresh_data();
        if matches!(
            self.play.game.as_ref().map(|g| &g.mode),
            Some(Mode::Reach(_) | Mode::Apple3d(_))
        ) {
            self.update_game_reach(dt, resumed, practice, following);
            return;
        }
        if matches!(
            self.play.game.as_ref().map(|g| &g.mode),
            Some(Mode::Pnf3d(_))
        ) {
            self.update_game_3d(dt, resumed, practice, following);
            return;
        }
        let hand = self.tracker.hand.filter(|_| following);
        let elevation = self.tracker.pose.map_or(0.0, |p| p.elevation_deg);
        let Some(game) = self.play.game.as_mut() else {
            return;
        };
        game.practice |= practice;
        if game.stage == Stage::Finished {
            return;
        }
        if hand.is_none() || resumed {
            // The hand moved unseen: the next stroke, and the blade trail drawn
            // for it, start where the hand is seen again.
            game.interrupt();
            self.play.fx.trail.clear();
        }
        let Some(hand) = hand else {
            return;
        };
        if game.stage == Stage::Playing {
            self.play.fx.add_trail(hand);
        }
        let events = game.update(hand, elevation, dt);
        self.handle_game_events(&events);
    }

    pub fn handle_game_events(&mut self, events: &[GameEvent]) {
        for event in events {
            crate::ui::game_view::apply_event(self, *event);
        }
    }

    /// One frame's data work: sync, sensor frames, tracking and the game.
    pub(crate) fn advance(&mut self, dt: f64) {
        if let Some(signed_in) = self.auth.poll() {
            self.on_signed_in(signed_in);
        }
        self.store.poll();
        self.route_patient();
        if self.simulated() {
            crate::demo::autopilot(self, dt);
            self.sim.tick(&self.sensor, dt);
        }
        let frames = self.sensor.drain();
        // After draining, so frames from a new board are never fed to the old calibration.
        self.note_wifi_sender(self.sensor.stats().wifi_sender);
        let resumed = self.tracker.feed(&frames);
        self.update_game(dt, resumed);
        self.update_lab(dt, resumed);
    }
}

impl eframe::App for KinetismApp {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        let ctx = ui.ctx().clone();
        let dt = f64::from(ctx.input(|i| i.stable_dt).clamp(0.0, 0.1));
        self.advance(dt);

        if self.auth.needs_login() {
            egui::CentralPanel::default()
                .frame(
                    egui::Frame::new()
                        .fill(theme::BG)
                        .inner_margin(Margin::same(20)),
                )
                .show(ui, |ui| self.login_screen(ui));
            return;
        }

        egui::Panel::top("top")
            .frame(
                egui::Frame::new()
                    .fill(theme::DEEP)
                    .inner_margin(Margin::symmetric(16, 10)),
            )
            .show(ui, |ui| self.top_bar(ui));
        egui::Panel::bottom("status")
            .frame(
                egui::Frame::new()
                    .fill(theme::DEEP)
                    .inner_margin(Margin::symmetric(16, 6)),
            )
            .show(ui, |ui| self.status_bar(ui));
        egui::CentralPanel::default()
            .frame(
                egui::Frame::new()
                    .fill(theme::BG)
                    .inner_margin(Margin::same(20)),
            )
            .show(ui, |ui| match self.screen {
                Screen::Profile => self.profile_screen(ui),
                Screen::Welcome => self.welcome_screen(ui),
                Screen::Approval => self.approval_screen(ui),
                Screen::Results => self.results_screen(ui),
                Screen::Caregiver => self.caregiver_screen(ui),
                Screen::Summary => self.summary_screen(ui),
                Screen::Messages => self.messages_screen(ui),
                Screen::Patients if self.is_patient_account() => self.welcome_screen(ui),
                Screen::Patients => self.patients_screen(ui),
                Screen::Hub => self.hub_screen(ui),
                Screen::Measure => self.measure_screen(ui),
                Screen::Play => self.play_screen(ui),
                Screen::Lab3d => self.lab_screen(ui),
                Screen::Progress => self.progress_screen(ui),
                Screen::Records => self.records_screen(ui),
            });
        if self.simulated() && self.demo.is_none() {
            self.simulator_window(&ctx);
        }
        self.toast_overlay(&ctx);
        if self.sensor.state().is_live()
            || self.play.game.is_some()
            || self.screen == Screen::Lab3d
            || !self.play.fx.particles.is_empty()
        {
            ctx.request_repaint();
        }
        crate::demo::tick(self, &ctx, dt);
    }

    fn clear_color(&self, _visuals: &egui::Visuals) -> [f32; 4] {
        Color32::from_rgb(0x10, 0x1B, 0x22).to_normalized_gamma_f32()
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::game::pnf::Phase;
    use crate::game::{APPLES_PER_ROUND, Mode, Pt, is_unlocked};
    use crate::kinematics::{SAMPLES_PER_POSE, SimArm};
    use crate::sensor::TimedFrame;
    use crate::sensor::frame::SensorFrame;
    use std::path::Path;
    use std::time::Duration;

    /// Scratch folder under the git-ignored `target` directory.
    pub(crate) fn test_dir(name: &str) -> PathBuf {
        PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("target")
            .join("test-data")
            .join(crate::model::new_id(name))
    }

    /// The app without a window: a local-only store in `dir`, sensor tasks on
    /// a runtime that is never driven (no radio, no socket) and no speech.
    pub(crate) fn test_app(dir: &Path) -> KinetismApp {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .expect("runtime");
        let ctx = egui::Context::default();
        let store = DataStore::open(
            runtime.handle(),
            ctx.clone(),
            None,
            dir.join(cache_file_name(None)),
        );
        let sensor = SensorHub::new(runtime.handle(), ctx, 0);
        let mut app = KinetismApp::assemble(runtime, store, sensor, Voice::muted(), None, None);
        // The existing app tests exercise the classic 2D game; 3D has its own tests.
        app.play.view3d = false;
        app
    }

    pub(crate) fn demo(scenario: &str) -> Demo {
        Demo {
            scenario: scenario.into(),
            screenshot: None,
            started: Instant::now(),
            delay: 6.0,
            requested: false,
            clock: 0.0,
            cal_timer: 0.0,
        }
    }

    fn patient(id: &str) -> Patient {
        Patient {
            id: id.into(),
            name: format!("Patient {id}"),
            code: id.to_uppercase(),
            arm: None,
            affected_side: Some(Side::Right),
            updated_at: None,
        }
    }

    /// Rest-only calibration from simulated sensor frames.
    fn calibrate(tracker: &mut ArmTracker) {
        let (upper, forearm) = SimArm::new(tracker.side).quats();
        let frames: Vec<TimedFrame> = (0..SAMPLES_PER_POSE)
            .map(|_| TimedFrame {
                frame: SensorFrame {
                    upper: Some(upper),
                    forearm: Some(forearm),
                },
                at: Instant::now(),
            })
            .collect();
        tracker.start_rest_capture();
        tracker.feed(&frames);
        tracker.skip_forward_pose();
        assert!(tracker.is_calibrated());
    }

    /// Starts the Simulator and calibrates with its rest and forward presets.
    pub(crate) fn calibrate_simulator(app: &mut KinetismApp) {
        app.switch_source(Source::Simulator);
        app.sim.rest_pose();
        app.tracker.start_rest_capture();
        app.advance(1.05);
        app.sim.forward_pose();
        app.tracker.start_forward_capture();
        app.advance(1.05);
        assert!(app.tracker.is_calibrated(), "{:?}", app.tracker.message);
    }

    /// `frames` packets from a Wi-Fi board on `arm`'s upper arm, then one app
    /// frame of `dt` seconds: a real sensor, minus the socket.
    pub(crate) fn wifi(app: &mut KinetismApp, arm: &SimArm, frames: usize, dt: f64) {
        let (upper, _) = arm.quats();
        for _ in 0..frames {
            app.sensor.inject(
                Source::Wifi,
                SensorFrame {
                    upper: Some(upper),
                    forearm: None,
                },
            );
        }
        app.advance(dt);
    }

    /// Connects a Wi-Fi board strapped like `arm` and calibrates it.
    pub(crate) fn calibrate_wifi(app: &mut KinetismApp, arm: &mut SimArm) {
        app.switch_source(Source::Wifi);
        (arm.elevation_deg, arm.plane_deg, arm.elbow_deg) = (0.0, 0.0, 0.0);
        app.tracker.start_rest_capture();
        wifi(app, arm, SAMPLES_PER_POSE, 0.0);
        (arm.elevation_deg, arm.plane_deg) = (60.0, 90.0);
        app.tracker.start_forward_capture();
        wifi(app, arm, SAMPLES_PER_POSE, 0.0);
        assert!(app.tracker.is_calibrated(), "{:?}", app.tracker.message);
    }

    fn round(app: &KinetismApp) -> &Game {
        app.play.game.as_ref().expect("a round")
    }

    fn round_game(app: &KinetismApp) -> &Game {
        round(app)
    }

    fn pnf_path(app: &KinetismApp) -> crate::game::pnf::Diagonal {
        match &round(app).mode {
            Mode::Pnf(r) => r.path,
            Mode::Apple(_) | Mode::Pnf3d(_) | Mode::Reach(_) | Mode::Apple3d(_) => {
                unreachable!("a 2D PNF level")
            }
        }
    }

    #[test]
    fn opening_another_patient_starts_over_but_reopening_the_same_one_does_not() {
        let dir = test_dir("switch");
        let mut app = test_app(&dir);
        for id in ["p1", "p2"] {
            app.store.upsert_patient(patient(id));
        }
        app.select_patient("p1", true);
        calibrate(&mut app.tracker);
        app.measure.stage = MeasureStage::Live;
        app.measure.last_record = Some("rec-p1".into());
        app.play.game = Some(Game::new(GameLevel::PnfD1, Side::Right, None, 8, true, 1));
        app.play.paused = true;
        app.play.unlocked = Some(GameLevel::PnfD2);

        app.select_patient("p1", true);
        assert!(app.tracker.is_calibrated(), "same patient, same straps");
        assert_eq!(
            (app.measure.stage, app.measure.last_record.as_deref()),
            (MeasureStage::Live, Some("rec-p1"))
        );
        assert!(app.play.game.is_some());

        app.select_patient("p2", true);
        assert!(
            !app.tracker.is_calibrated(),
            "both patients have the right arm affected, yet the straps were redone"
        );
        assert_eq!(
            app.measure.stage,
            MeasureStage::Setup,
            "Continue leads to calibration, not straight to Live"
        );
        assert!(
            app.measure.last_record.is_none(),
            "patient 1's attempt card and grade buttons are gone"
        );
        assert!(app.play.game.is_none() && app.play.result.is_none());
        assert!(app.play.unlocked.is_none() && !app.play.paused);
        assert_eq!(app.screen, Screen::Hub);
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Ends the running Level 0 round at 95 %, as the game loop would.
    fn end_round(app: &mut KinetismApp) {
        let game = app.play.game.as_mut().expect("a running game");
        if let Mode::Apple(round) = &mut game.mode {
            round.scores = vec![0.95; APPLES_PER_ROUND as usize];
            round.done = APPLES_PER_ROUND;
        }
        game.stage = Stage::Finished;
        let finished = GameEvent::Finished {
            score: game.final_score(),
            stars: game.stars(),
        };
        app.handle_game_events(&[finished]);
    }

    #[test]
    fn a_simulator_round_is_shown_but_never_saved_or_unlocking() {
        let dir = test_dir("practice-game");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        app.select_patient("p1", false);

        calibrate_simulator(&mut app);
        app.start_game(GameLevel::AppleTrace);
        app.advance(3.1);
        assert_eq!(round(&app).stage, Stage::Playing, "the simulator plays");
        end_round(&mut app);
        let shown = app.play.result.clone().expect("the result is shown");
        assert_eq!(shown.score_percent, 95.0);
        assert!(app.store.games.is_empty(), "not saved or synced");
        assert!(app.play.unlocked.is_none());
        assert!(!is_unlocked(
            &app.store.games_for("p1"),
            GameLevel::PnfD1,
            false
        ));

        app.demo = Some(demo("hub"));
        app.start_game(GameLevel::AppleTrace);
        app.advance(3.1);
        end_round(&mut app);
        assert_eq!(
            app.store.games.len(),
            1,
            "demo mode keeps saving to its throwaway store"
        );
        assert_eq!(app.play.unlocked, Some(GameLevel::PnfD1));

        app.demo = None;
        let mut arm = SimArm::new(Side::Right);
        calibrate_wifi(&mut app, &mut arm);
        app.start_game(GameLevel::AppleTrace);
        wifi(&mut app, &arm, 1, 3.1);
        assert_eq!(round(&app).stage, Stage::Playing, "the Wi-Fi sensor plays");
        end_round(&mut app);
        assert_eq!(
            app.store.games.len(),
            2,
            "rounds played with a sensor are saved"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn leaving_the_simulator_leaves_nothing_that_could_be_saved() {
        // "Stop simulator" and closing its window both switch to no source.
        for exit in [Source::None, Source::Wifi, Source::Bluetooth] {
            let dir = test_dir("leave-sim");
            let mut app = test_app(&dir);
            app.store.upsert_patient(patient("p1"));
            app.select_patient("p1", false);
            calibrate_simulator(&mut app);
            (app.sim.arm.elevation_deg, app.sim.arm.plane_deg) = (95.0, 0.0);
            app.advance(0.1);
            assert!(app.tracker.peak_elevation > 90.0, "a simulated peak");

            app.play.bombs = false;
            app.start_game(GameLevel::PnfD1);
            app.advance(3.1);
            app.sim.input = SimInput::HandTarget(pnf_path(&app).start);
            for _ in 0..20 {
                app.advance(0.05);
            }
            assert!(
                matches!(&round(&app).mode, Mode::Pnf(r) if r.rep == 1),
                "the simulator started a rep"
            );
            app.play.paused = true;

            app.switch_source(exit);
            assert!(
                app.play.game.is_none() && app.play.result.is_none(),
                "{exit:?}: no round left to end and save"
            );
            assert!(app.play.unlocked.is_none() && !app.play.paused);
            assert!(
                !app.tracker.is_calibrated() && app.tracker.pose.is_none(),
                "{exit:?}: the simulator's calibration is gone"
            );
            assert_eq!(
                (app.tracker.peak_elevation, app.tracker.peak_pose),
                (0.0, None),
                "{exit:?}: no simulated peak left to record"
            );
            assert!(app.tracker.history.is_empty());
            assert!(app.store.games.is_empty() && app.store.records.is_empty());
            let _ = std::fs::remove_dir_all(&dir);
        }
    }

    #[test]
    fn the_real_game_plays_levels_1_and_2_in_3d_with_the_shared_tracked_arm() {
        for (level, scenario_name) in [(GameLevel::PnfD1, "D1"), (GameLevel::PnfD2, "D2")] {
            let dir = test_dir("game-3d");
            let mut app = test_app(&dir);
            app.play.view3d = true;
            app.store.upsert_patient(patient("p1"));
            app.select_patient("p1", false);
            calibrate_simulator(&mut app);

            app.start_game(level);
            let Mode::Pnf3d(round) = &round(&app).mode else {
                panic!("{scenario_name}: the real game launched the 2D round");
            };
            assert_eq!(
                round.config.pattern,
                if level == GameLevel::PnfD1 {
                    crate::pnf3d::PnfPattern::D1Flexion
                } else {
                    crate::pnf3d::PnfPattern::D2Flexion
                },
            );
            let reps = round.config.reps;
            // The forearm neutral is captured first; the movement starts at "Go".
            assert!(app.play.pending_scenario.is_some());
            app.advance(3.3);
            app.advance(0.05); // the first frame of play starts the movement
            assert_eq!(
                app.sim.input,
                SimInput::Scenario,
                "the simulator plays the pattern"
            );
            assert!(
                app.tracker.has_rotation_calibration(),
                "the palm needs the neutral"
            );

            // Play the whole round through the real frame loop: sensor packets,
            // calibration, forward kinematics, 3D collision, scoring.
            for _ in 0..(f64::from(reps) * 8.0 / 0.05) as usize + 400 {
                app.advance(0.05);
                if app.play.result.is_some() {
                    break;
                }
            }
            let game = round_game(&app);
            assert_eq!(
                game.stage,
                Stage::Finished,
                "{scenario_name}: the round completes"
            );
            let Mode::Pnf3d(finished) = &game.mode else {
                unreachable!()
            };
            assert_eq!(finished.scored_reps(), reps);
            assert!(
                finished
                    .results
                    .iter()
                    .all(|r| r.fruits_sliced == r.fruits_total)
            );
            assert!(
                game.final_score() > 90.0,
                "{scenario_name}: {}",
                game.final_score()
            );
            let result = app.play.result.as_ref().expect("a result screen");
            assert_eq!(result.level, level);
            // The arm drawn is the tracked one: the blade trail followed the wrist.
            assert!(app.tracker.skeleton().is_some());
            // Simulator rounds are practice: shown, never saved, never unlocking.
            assert!(app.store.games.is_empty(), "practice round was saved");
            assert!(app.play.unlocked.is_none());
            let _ = std::fs::remove_dir_all(&dir);
        }
    }

    /// The tracked arm must equal the simulated joints: wrist, elbow, forearm
    /// rotation and palm all come through the sensor pipeline.
    fn assert_arm_matches_the_simulated_joints(app: &KinetismApp, what: &str) {
        let truth = app.sim.truth().expect("a running scenario");
        let side = app.side();
        let want = truth.skeleton(side);
        let got = app.tracker.skeleton().expect("a tracked arm");
        let pose = app.tracker.pose.expect("a pose");
        assert!(
            (got.wrist - want.wrist).length() < 0.03,
            "{what}: wrist {:?} vs {:?}",
            got.wrist,
            want.wrist
        );
        assert!(
            (pose.elbow_flexion_deg.unwrap() - truth.elbow_deg).abs() < 2.0,
            "{what}: elbow {:?} vs {}",
            pose.elbow_flexion_deg,
            truth.elbow_deg
        );
        let rotation = app
            .tracker
            .reliable_rotation_deg()
            .expect("a forearm rotation estimate");
        assert!(
            (rotation - truth.pronation_deg).abs() < 2.0,
            "{what}: forearm rotation {rotation} vs {}",
            truth.pronation_deg
        );
        let palm = got.palm_normal.angle_to(want.palm_normal).to_degrees();
        let thumb = got.thumb_dir.angle_to(want.thumb_dir).to_degrees();
        assert!(
            palm < 3.0 && thumb < 3.0,
            "{what}: palm {palm} deg, thumb {thumb} deg off"
        );
    }

    #[test]
    fn the_lab_and_the_real_game_show_the_same_simulated_joint_state() {
        use crate::clinical::Side;
        for side in [Side::Right, Side::Left] {
            // The 3D Lab.
            let dir = test_dir("same-state-lab");
            let mut app = test_app(&dir);
            app.store.upsert_patient(patient("p1"));
            app.select_patient("p1", false);
            app.set_side(side);
            app.run_lab_demo();
            let mut checked = 0;
            let mut elbow_seen = (f64::MAX, f64::MIN);
            for _ in 0..900 {
                app.advance(0.05);
                if app.sim.truth().is_some() && app.tracker.has_rotation_calibration() {
                    assert_arm_matches_the_simulated_joints(&app, &format!("lab {side:?}"));
                    let e = app.sim.truth().unwrap().elbow_deg;
                    elbow_seen = (elbow_seen.0.min(e), elbow_seen.1.max(e));
                    checked += 1;
                }
            }
            assert!(
                checked > 300,
                "{side:?}: the Lab ran its scenario ({checked})"
            );
            assert!(
                elbow_seen.1 - elbow_seen.0 > 25.0,
                "the Lab elbow moved: {elbow_seen:?}"
            );
            let _ = std::fs::remove_dir_all(&dir);

            // The real game, both diagonals.
            for level in [GameLevel::PnfD1, GameLevel::PnfD2] {
                let dir = test_dir("same-state-game");
                let mut app = test_app(&dir);
                app.play.view3d = true;
                app.store.upsert_patient(patient("p1"));
                app.select_patient("p1", false);
                app.set_side(side);
                calibrate_simulator(&mut app);
                app.start_game(level);
                let mut checked = 0;
                let mut elbow_seen = (f64::MAX, f64::MIN);
                let mut rotation_seen = (f64::MAX, f64::MIN);
                for _ in 0..900 {
                    app.advance(0.05);
                    if let Some(t) = app.sim.truth() {
                        assert_arm_matches_the_simulated_joints(
                            &app,
                            &format!("game {level:?} {side:?}"),
                        );
                        elbow_seen = (elbow_seen.0.min(t.elbow_deg), elbow_seen.1.max(t.elbow_deg));
                        rotation_seen = (
                            rotation_seen.0.min(t.pronation_deg),
                            rotation_seen.1.max(t.pronation_deg),
                        );
                        checked += 1;
                    }
                    if app.play.result.is_some() {
                        break;
                    }
                }
                assert!(
                    checked > 200,
                    "{level:?} {side:?}: the game ran its scenario ({checked})"
                );
                assert!(
                    elbow_seen.1 - elbow_seen.0 > 25.0,
                    "{level:?} {side:?}: elbow moved {elbow_seen:?}"
                );
                assert!(
                    rotation_seen.1 - rotation_seen.0 > 40.0,
                    "{level:?} {side:?}: forearm rotated {rotation_seen:?}"
                );
                let _ = std::fs::remove_dir_all(&dir);
            }
        }
    }

    /// Plays one whole simulated 3D round through the real frame loop.
    fn play_simulated_3d_round(app: &mut KinetismApp, level: GameLevel) {
        app.start_game(level);
        let reps = match &round(app).mode {
            Mode::Pnf3d(r) => r.config.reps,
            _ => panic!("a 3D round"),
        };
        for _ in 0..(f64::from(reps) * 8.0 / 0.05) as usize + 600 {
            app.advance(0.05);
            if app.play.result.is_some() {
                break;
            }
        }
        assert!(app.play.result.is_some(), "the round finished");
    }

    #[test]
    fn a_simulated_reach_round_runs_to_the_end_as_practice_and_saves_nothing() {
        for level in GameLevel::REACH.into_iter().chain(GameLevel::ACTIVE) {
            let dir = test_dir("game-reach");
            let mut app = test_app(&dir);
            app.store.upsert_patient(patient("p1"));
            app.select_patient("p1", false);
            calibrate_simulator(&mut app);
            app.start_game(level);
            assert!(matches!(round(&app).mode, Mode::Reach(_)));
            for _ in 0..12_000 {
                app.advance(0.05);
                if app.play.result.is_some() {
                    break;
                }
            }
            let result = app.play.result.clone().expect("the round finished");
            assert_eq!(result.level, level);
            assert!(
                result.score_percent > 80.0,
                "{level:?} {}",
                result.score_percent
            );
            assert!(
                app.store.games.is_empty(),
                "simulator rounds are never saved"
            );
            let _ = std::fs::remove_dir_all(&dir);
        }
    }

    #[test]
    fn a_simulated_3d_apple_round_traces_all_three_apples_and_saves_nothing() {
        for side in [Side::Right, Side::Left] {
            let dir = test_dir("game-apple3d");
            let mut app = test_app(&dir);
            let mut p = patient("p1");
            p.affected_side = Some(side);
            app.store.upsert_patient(p);
            app.select_patient("p1", false);
            calibrate_simulator(&mut app);
            app.play.view3d = true;
            app.start_game(GameLevel::AppleTrace);
            assert!(matches!(round(&app).mode, Mode::Apple3d(_)));
            for _ in 0..20_000 {
                app.advance(0.05);
                if app.play.result.is_some() {
                    break;
                }
            }
            let result = app.play.result.clone().expect("the round finished");
            assert_eq!(result.level, GameLevel::AppleTrace);
            assert_eq!(result.reps, 3, "{side:?}: all three apples");
            assert!(
                result.score_percent > 80.0,
                "{side:?} {}",
                result.score_percent
            );
            assert!(
                app.store.games.is_empty(),
                "simulator rounds are never saved"
            );
            let _ = std::fs::remove_dir_all(&dir);
        }
    }

    #[test]
    fn the_real_game_assesses_forearm_rotation_only_when_the_physio_enables_it() {
        use crate::forearm::RotationDirection;
        use crate::pnf3d::{RotationOutcome, RotationRule};
        let play = |assess: bool, expected: RotationDirection| {
            let dir = test_dir("game-rotation");
            let mut app = test_app(&dir);
            app.play.view3d = true;
            app.play.assess_rotation = assess;
            app.play.rotation_rule = RotationRule::placeholder(expected);
            app.store.upsert_patient(patient("p1"));
            app.select_patient("p1", false);
            calibrate_simulator(&mut app);
            play_simulated_3d_round(&mut app, GameLevel::PnfD2);
            let game = round(&app);
            let Mode::Pnf3d(r) = &game.mode else {
                unreachable!()
            };
            let outcomes: Vec<RotationOutcome> = r.results.iter().map(|x| x.rotation).collect();
            let out = (
                game.final_score(),
                r.rotation_rate(),
                outcomes,
                app.lab.last_rep.clone(),
                r.config.rotation,
            );
            let _ = std::fs::remove_dir_all(&dir);
            out
        };
        let (off_score, off_rate, off_outcomes, off_last, off_rule) =
            play(false, RotationDirection::Supination);
        assert_eq!(off_rate, None);
        assert!(off_rule.is_none());
        assert!(off_outcomes.iter().all(|o| *o == RotationOutcome::Disabled));
        let last = off_last.expect("a last repetition");
        assert!(
            last.report(off_rule.as_ref()).rotation.is_none(),
            "no rotation verdict when not assessed"
        );
        assert!(
            off_score > 90.0,
            "the game plays normally without rotation: {off_score}"
        );

        // The simulated D2 flexion supinates: the expected direction is reached...
        let (score, rate, outcomes, last, rule) = play(true, RotationDirection::Supination);
        assert_eq!(rate, Some(1.0), "{outcomes:?}");
        assert_eq!(
            score, off_score,
            "assessing rotation does not change the score"
        );
        let report = last.expect("a last repetition").report(rule.as_ref());
        assert!(report.spatial_ok);
        assert!(report.rotation.expect("assessed").1.starts_with("Reached"));

        // ...and the opposite expectation is not, with the same spatial result.
        let (score, rate, _, last, rule) = play(true, RotationDirection::Pronation);
        assert_eq!(rate, Some(0.0));
        assert_eq!(score, off_score);
        let report = last.expect("a last repetition").report(rule.as_ref());
        assert!(
            report.spatial_ok,
            "path and fruit are judged apart from the forearm"
        );
        assert!(
            report
                .rotation
                .expect("assessed")
                .1
                .starts_with("Not reached")
        );
    }

    #[test]
    fn the_palm_and_the_forearm_angle_turn_during_the_real_game() {
        let dir = test_dir("game-palm");
        let mut app = test_app(&dir);
        app.play.view3d = true;
        app.store.upsert_patient(patient("p1"));
        app.select_patient("p1", false);
        calibrate_simulator(&mut app);
        app.start_game(GameLevel::PnfD2);
        let mut palms = Vec::new();
        let mut angles = Vec::new();
        for _ in 0..700 {
            app.advance(0.05);
            if app.sim.truth().is_some()
                && let (Some(sk), Some(a)) =
                    (app.tracker.skeleton(), app.tracker.reliable_rotation_deg())
            {
                palms.push(sk.palm_normal);
                angles.push(a);
            }
        }
        assert!(palms.len() > 300, "{}", palms.len());
        let widest = palms
            .iter()
            .flat_map(|a| palms.iter().map(move |b| a.angle_to(*b).to_degrees()))
            .fold(0.0, f64::max);
        assert!(
            widest > 60.0,
            "the palm turned {widest} deg during the round"
        );
        let (lo, hi) = angles
            .iter()
            .fold((f64::MAX, f64::MIN), |(l, h), v| (l.min(*v), h.max(*v)));
        assert!(
            hi - lo > 40.0,
            "the displayed forearm angle moved {lo}..{hi}"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_3d_game_scores_nothing_while_sensor_data_is_missing() {
        let dir = test_dir("game-3d-gap");
        let mut app = test_app(&dir);
        app.play.view3d = true;
        app.store.upsert_patient(patient("p1"));
        app.select_patient("p1", false);
        calibrate_simulator(&mut app);
        app.start_game(GameLevel::PnfD2);
        app.advance(3.1);
        // Stop the simulator's packets: the arm freezes, data goes stale.
        app.sim.stop_scenario();
        app.sensor.disconnect();
        // Data freshness is wall-clock time: wait until the last frame is stale.
        std::thread::sleep(std::time::Duration::from_millis(400));
        for _ in 0..400 {
            app.advance(0.05);
        }
        let Mode::Pnf3d(r) = &round(&app).mode else {
            panic!("3D round")
        };
        assert_eq!((r.rep, r.scored_reps(), r.points), (0, 0, 0));
        assert!(!app.tracker.has_fresh_data());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn level_zero_and_the_2d_game_keep_working_and_levels_choose_their_view() {
        let dir = test_dir("game-views");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        app.select_patient("p1", false);
        calibrate_simulator(&mut app);
        app.play.view3d = true;
        app.start_game(GameLevel::AppleTrace);
        assert!(
            matches!(&round(&app).mode, Mode::Apple3d(_)),
            "Level 0 is a 3D trace in the 3D view"
        );
        app.play.view3d = false;
        app.start_game(GameLevel::AppleTrace);
        assert!(
            matches!(&round(&app).mode, Mode::Apple(_)),
            "the 2D apple stays available to the physiotherapist"
        );
        app.start_game(GameLevel::PnfD1);
        assert!(
            matches!(&round(&app).mode, Mode::Pnf(_)),
            "classic 2D stays available"
        );
        app.play.view3d = true;
        app.start_game(GameLevel::PnfD1);
        assert!(matches!(&round(&app).mode, Mode::Pnf3d(_)));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_summary_lists_todays_saved_rounds_with_their_upload_state() {
        let dir = test_dir("summary");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        app.select_patient("p1", false);
        let p = app.current_patient().unwrap();
        let mut local = Game::new(GameLevel::AppleTrace, Side::Right, None, 5, false, 1)
            .to_session(&p, chrono::Utc::now());
        local.id = "local".into();
        let mut planned = local.clone();
        planned.id = "planned".into();
        planned.plan_item_id = Some("item".into());
        app.store.add_game(local.clone());
        app.store.add_game(planned.clone());
        use crate::store::GameUpload;
        assert_eq!(app.store.game_upload(&local), GameUpload::DeviceOnly);
        assert_eq!(
            app.store.game_upload(&planned),
            GameUpload::DeviceOnly,
            "no online account: never claimed as uploaded"
        );
        let games = app.store.games_for("p1");
        let today = chrono::Local::now().date_naive();
        assert_eq!(crate::ui::summary::rounds_on(&games, today).len(), 2);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_round_the_simulator_ever_drove_is_never_saved() {
        let dir = test_dir("practice-flag");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        app.select_patient("p1", false);
        let mut arm = SimArm::new(Side::Right);
        calibrate_wifi(&mut app, &mut arm);
        app.start_game(GameLevel::AppleTrace);
        wifi(&mut app, &arm, 1, 3.1);
        assert!(!round(&app).practice, "started and played with a sensor");

        calibrate_simulator(&mut app);
        assert!(
            round(&app).practice,
            "marked as soon as the simulator drives it"
        );
        // Leaving the simulator discards the round; save it from that to show
        // the mark alone keeps it out of the patient's data.
        let practised = app.play.game.take();
        calibrate_wifi(&mut app, &mut arm);
        app.play.game = practised;
        end_round(&mut app);
        assert!(app.play.result.is_some(), "the result is still shown");
        assert!(app.store.games.is_empty() && app.play.unlocked.is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_short_gap_in_the_sensor_frames_restarts_the_stroke() {
        // An app frame usually runs inside the gap and sees the data go stale.
        // A gap just past the limit can fall between two app frames: then only
        // the frame that ends it tells the game.
        for (gap_ms, app_frame_inside_the_gap) in [(400, true), (260, false)] {
            let dir = test_dir("stall");
            let mut app = test_app(&dir);
            app.store.upsert_patient(patient("p1"));
            app.select_patient("p1", false);
            let mut arm = SimArm::new(Side::Right);
            calibrate_wifi(&mut app, &mut arm);
            app.play.bombs = false;
            app.start_game(GameLevel::PnfD1);
            wifi(&mut app, &arm, 1, 3.1);
            let path = pnf_path(&app);
            // One frame per app frame, as the Wi-Fi board forwards them (25 Hz):
            // the hand smoother then really runs between game updates.
            let mut reach = |app: &mut KinetismApp, to: Pt, frames: usize| {
                arm.set_hand_target(to[0], to[1]);
                for _ in 0..frames {
                    wifi(app, &arm, 1, 0.04);
                }
            };
            reach(&mut app, path.start, 12);
            assert!(
                matches!(&round(&app).mode, Mode::Pnf(r) if r.phase == Phase::Swipe),
                "rep 1 starts at the basket"
            );

            // A gap far below the 1.5 s "no live data" pause, while the hand
            // moves to the top.
            app.tracker.last_frame_at = Instant::now().checked_sub(Duration::from_millis(gap_ms));
            if app_frame_inside_the_gap {
                app.advance(0.05);
            }
            reach(&mut app, path.end, 1);
            assert_eq!(
                app.play.fx.trail.len(),
                1,
                "the blade is drawn from where the hand reappears"
            );
            reach(&mut app, path.end, 11);
            let Mode::Pnf(r) = &round(&app).mode else {
                unreachable!("a PNF level")
            };
            assert_eq!(r.phase, Phase::Return, "the top was reached");
            assert!(
                r.fruits.iter().all(|f| !f.sliced),
                "nothing is sliced across a {gap_ms} ms gap"
            );
            let _ = std::fs::remove_dir_all(&dir);
        }
    }

    #[test]
    fn a_different_wifi_board_needs_a_new_calibration() {
        let dir = test_dir("wifi");
        let mut app = test_app(&dir);
        let first: IpAddr = "192.168.1.20".parse().expect("address");
        let second: IpAddr = "192.168.1.21".parse().expect("address");
        calibrate(&mut app.tracker);
        for sender in [Some(first), None, Some(first)] {
            app.note_wifi_sender(sender);
        }
        assert!(
            app.tracker.is_calibrated() && app.toast.is_none(),
            "the same board, back after a gap, keeps its calibration"
        );

        app.note_wifi_sender(Some(second));
        assert!(
            !app.tracker.is_calibrated(),
            "another board's mounting is unknown"
        );
        let toast = app.toast.take().expect("the physio is told");
        assert!(
            toast.error && toast.text.contains("192.168.1.21"),
            "{}",
            toast.text
        );

        app.switch_source(Source::Wifi);
        calibrate(&mut app.tracker);
        app.note_wifi_sender(Some(first));
        assert!(
            app.tracker.is_calibrated() && app.toast.is_none(),
            "the first board after reconnecting is not a change"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    fn sign_in_as(app: &mut KinetismApp, role: crate::auth::Role) {
        app.auth.phase = crate::auth::Phase::SignedIn(crate::auth::Identity {
            user: crate::supabase::client::UserInfo {
                id: "u1".into(),
                email: Some("x@example.test".into()),
            },
            role,
            full_name: String::new(),
        });
    }

    #[test]
    fn a_patient_account_opens_its_own_record_on_the_welcome_screen() {
        let dir = test_dir("route-patient");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        sign_in_as(&mut app, crate::auth::Role::Patient);
        app.advance(0.0);
        assert_eq!(app.screen, Screen::Welcome);
        assert_eq!(app.current_patient().map(|p| p.id), Some("p1".into()));
        // Back never leads to a patient list for a patient account.
        app.screen = Screen::Hub;
        app.back();
        assert_eq!(app.screen, Screen::Welcome);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_patient_walks_shoulder_then_elbow_then_results_and_back_leaves_sensor_setup() {
        let dir = test_dir("test-flow");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        sign_in_as(&mut app, crate::auth::Role::Patient);
        app.advance(0.0);
        app.measure.stage = MeasureStage::Sensors;
        app.screen = Screen::Measure;
        app.back();
        assert_eq!(app.screen, Screen::Welcome);
        app.measure.stage = MeasureStage::Live;
        app.measure.movement = Movement::ShoulderAbduction;
        app.screen = Screen::Measure;
        app.advance_test();
        assert_eq!(app.measure.movement, Movement::ElbowFlexion);
        assert_eq!(app.screen, Screen::Measure);
        app.advance_test();
        assert_eq!(app.screen, Screen::Results);
        assert_eq!(app.measure.movement, Movement::ShoulderAbduction);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_physiotherapist_account_is_not_sent_to_a_patient_home() {
        let dir = test_dir("route-physio");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        sign_in_as(&mut app, crate::auth::Role::Physiotherapist);
        app.advance(0.0);
        assert_eq!(app.screen, Screen::Patients);
        assert!(app.current_patient().is_none());
        // Opening a patient goes to the profile; back from the hub returns there.
        app.select_patient("p1", true);
        assert_eq!(app.screen, Screen::Profile);
        app.screen = Screen::Hub;
        app.back();
        assert_eq!(app.screen, Screen::Profile);
        app.back();
        assert_eq!(app.screen, Screen::Patients);
        let _ = std::fs::remove_dir_all(&dir);
    }

    fn plan_with(
        patient_id: &str,
        status: crate::supabase::plans::PlanStatus,
    ) -> crate::supabase::plans::Plan {
        use crate::supabase::plans::{Plan, PlanItem};
        Plan {
            id: "plan".into(),
            patient_id: patient_id.into(),
            version: 1,
            status,
            rationale: String::new(),
            decision_notes: String::new(),
            decided_at: None,
            valid_until: None,
            created_at: None,
            items: vec![PlanItem {
                id: "item-d1".into(),
                exercise_key: "pnf_d1".into(),
                exercise_level: 1,
                assistance_mode: "passive".into(),
                reps: Some(8),
                caregiver_required: true,
                caregiver_instructions: String::new(),
                resistance_note: String::new(),
            }],
        }
    }

    #[test]
    fn a_round_played_against_a_plan_item_uses_its_prescribed_reps() {
        use crate::supabase::plans::PlanStatus;
        let dir = test_dir("plan-reps");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        sign_in_as(&mut app, crate::auth::Role::Patient);
        app.advance(0.0);
        let mut plan = plan_with("p1", PlanStatus::Approved);
        plan.items[0].reps = Some(3);
        app.store.plans = vec![plan.clone()];
        app.store.settings.reps_per_round = 8;
        app.start_game(GameLevel::PnfD1);
        let Mode::Pnf3d(r) = &round(&app).mode else {
            panic!("3D round")
        };
        assert_eq!(r.config.reps, 3, "the plan says 3, not the default 8");
        app.play.game = None;
        plan.items[0].exercise_key = "tabletop_slide".into();
        plan.items[0].reps = Some(2);
        app.store.plans = vec![plan];
        app.start_game(GameLevel::Tabletop);
        let Mode::Reach(r) = &round(&app).mode else {
            panic!("reach round")
        };
        assert_eq!(r.reps, 2);
        // A physiotherapist's own round has no plan item: the default applies.
        app.play.game = None;
        app.play.plan_item = None;
        assert_eq!(app.round_reps(8), 8);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_resistance_round_needs_the_physiotherapist_confirmed_present_each_time() {
        use crate::supabase::plans::PlanStatus;
        let dir = test_dir("resistance");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        sign_in_as(&mut app, crate::auth::Role::Patient);
        app.advance(0.0);
        let mut plan = plan_with("p1", PlanStatus::Approved);
        plan.items[0].exercise_key = "antigravity_raise".into();
        plan.items[0].exercise_level = 3;
        plan.items[0].assistance_mode = "supervised_resistance".into();
        plan.items[0].resistance_note = "Light manual resistance by the therapist".into();
        app.store.plans = vec![plan];
        app.start_game(GameLevel::AntiGravity);
        assert!(app.play.game.is_none(), "refused until confirmed");
        app.measure.test.supervisor_present = true;
        app.start_game(GameLevel::AntiGravity);
        assert!(app.play.game.is_some(), "starts once confirmed");
        assert_eq!(
            app.play
                .plan_item
                .as_ref()
                .map(|i| i.assistance_mode.as_str()),
            Some("supervised_resistance")
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_patient_account_can_only_start_exercises_from_an_approved_plan() {
        use crate::supabase::plans::PlanStatus;
        let dir = test_dir("gate-games");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        sign_in_as(&mut app, crate::auth::Role::Patient);
        app.advance(0.0);
        // No plan: refused.
        app.start_game(GameLevel::PnfD1);
        assert!(app.play.game.is_none());
        // Pending plan: still refused.
        app.store.plans = vec![plan_with("p1", PlanStatus::Pending)];
        app.start_game(GameLevel::PnfD1);
        assert!(app.play.game.is_none(), "pending is not playable");
        // Approved plan: only the approved exercise starts.
        app.store.plans = vec![plan_with("p1", PlanStatus::Approved)];
        app.start_game(GameLevel::PnfD2);
        assert!(app.play.game.is_none(), "pnf_d2 is not in the plan");
        app.start_game(GameLevel::AppleTrace);
        assert!(
            app.play.game.is_none(),
            "the 2D apple is not a plan exercise"
        );
        app.start_game(GameLevel::PnfD1);
        assert!(app.play.game.is_some());
        assert_eq!(
            app.play.plan_item.as_ref().map(|i| i.id.as_str()),
            Some("item-d1")
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_patient_account_always_gets_the_3d_fruit_round_but_a_physio_may_choose_2d() {
        use crate::supabase::plans::PlanStatus;
        let dir = test_dir("fruit-3d");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        sign_in_as(&mut app, crate::auth::Role::Patient);
        app.advance(0.0);
        app.store.plans = vec![plan_with("p1", PlanStatus::Approved)];
        app.play.view3d = false;
        app.start_game(GameLevel::PnfD1);
        assert!(matches!(round(&app).mode, Mode::Pnf3d(_)));
        app.play.game = None;
        // The physiotherapist keeps the 2D option.
        let handle = app.runtime_handle();
        app.auth.sign_out(&handle);
        sign_in_as(&mut app, crate::auth::Role::Physiotherapist);
        app.select_patient("p1", false);
        app.play.view3d = false;
        app.start_game(GameLevel::PnfD1);
        assert!(matches!(round(&app).mode, Mode::Pnf(_)));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_physiotherapist_session_carries_no_plan_item_and_stays_local() {
        let dir = test_dir("gate-physio");
        let mut app = test_app(&dir);
        app.store.upsert_patient(patient("p1"));
        sign_in_as(&mut app, crate::auth::Role::Physiotherapist);
        app.select_patient("p1", false);
        app.start_game(GameLevel::PnfD1);
        assert!(app.play.game.is_some());
        assert!(app.play.plan_item.is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
