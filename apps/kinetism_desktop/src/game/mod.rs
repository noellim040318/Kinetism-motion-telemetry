//! Fruit-Ninja-style PNF shoulder game: logic, scoring, unlocks and streaks.
//!
//! Coordinates are in arm lengths with the shoulder at the origin, x to the
//! patient's right (screen right, mirror view) and y up.

pub mod apple;
pub mod apple3d;
pub mod fx;
pub mod pnf;
pub mod reach;

use crate::clinical::Side;
use crate::model::{GameLevel, GameSession, Patient, SOURCE_DESKTOP, UNLOCK_SCORE_PERCENT, new_id};
use crate::pnf3d::{Frame, PnfConfig, PnfEvent as Pnf3dEvent, PnfPattern, RotationRule, Round3d};
use apple::{AppleTracer, TraceEvent, apple_path};
use apple3d::{Apple3dTracer, apple3d_path};
use chrono::{DateTime, Local, NaiveDate, Utc};
use pnf::{FruitKind, PnfEvent, PnfRound};
use reach::{Hand, ReachEvent, ReachKind, ReachRound};
use std::collections::BTreeSet;

pub type Pt = [f64; 2];

pub fn add(a: Pt, b: Pt) -> Pt {
    [a[0] + b[0], a[1] + b[1]]
}

pub fn sub(a: Pt, b: Pt) -> Pt {
    [a[0] - b[0], a[1] - b[1]]
}

pub fn scale(a: Pt, s: f64) -> Pt {
    [a[0] * s, a[1] * s]
}

pub fn lerp(a: Pt, b: Pt, t: f64) -> Pt {
    [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t]
}

pub fn dist(a: Pt, b: Pt) -> f64 {
    ((a[0] - b[0]).powi(2) + (a[1] - b[1]).powi(2)).sqrt()
}

/// Distance from point `p` to segment `a`-`b`.
pub fn seg_point_distance(a: Pt, b: Pt, p: Pt) -> f64 {
    let ab = sub(b, a);
    let len2 = ab[0] * ab[0] + ab[1] * ab[1];
    if len2 < 1e-12 {
        return dist(a, p);
    }
    let t = (((p[0] - a[0]) * ab[0] + (p[1] - a[1]) * ab[1]) / len2).clamp(0.0, 1.0);
    dist(lerp(a, b, t), p)
}

pub const APPLES_PER_ROUND: u32 = 3;
const COUNTDOWN: f64 = 3.0;
const APPLE_PAUSE: f64 = 1.4;

/// Diagonal length factor from the patient's best abduction range.
pub fn reach_from_rom(max_abduction_deg: Option<f64>) -> f64 {
    max_abduction_deg.map_or(0.9, |e| ((e - 20.0) / 110.0).clamp(0.5, 1.0))
}

/// Apple centre and radius sized to the patient's abduction range.
pub fn apple_geometry(max_abduction_deg: Option<f64>, side: Side) -> (Pt, f64) {
    let rom = max_abduction_deg.unwrap_or(100.0).clamp(30.0, 180.0);
    let radius = (0.12 + 0.18 * ((rom - 30.0) / 120.0)).clamp(0.12, 0.30);
    let elevation = (rom * 0.5).clamp(15.0, 70.0).to_radians();
    let reach = 0.92 - radius;
    (
        [
            side.sign() * elevation.sin() * reach,
            -elevation.cos() * reach,
        ],
        radius,
    )
}

pub fn stars_for(score_percent: f64) -> u8 {
    match score_percent {
        s if s >= 90.0 => 3,
        s if s >= UNLOCK_SCORE_PERCENT => 2,
        s if s >= 60.0 => 1,
        _ => 0,
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum GameEvent {
    Go,
    TraceStarted,
    TraceMilestone(u8),
    AppleSliced {
        center: Pt,
        radius: f64,
        score: f64,
    },
    RepStarted(u32),
    FruitSliced {
        pos: Pt,
        kind: FruitKind,
        clean: bool,
    },
    BombHit(Pt),
    ReachedTop,
    /// A reach target was held long enough (reach games).
    TargetReached,
    /// One 3D apple outline was finished or given up (score 0..1).
    Apple3dDone {
        score: f64,
    },
    RepDone {
        clean: bool,
        combo: u32,
    },
    Finished {
        score: f64,
        stars: u8,
    },
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Stage {
    Countdown(f64),
    Playing,
    Finished,
}

#[derive(Clone, Debug)]
pub struct AppleRound {
    pub tracer: AppleTracer,
    pub done: u32,
    pub scores: Vec<f64>,
    pub accuracies: Vec<f64>,
    pub coverages: Vec<f64>,
    pub pause: f64,
    pub points: i64,
}

/// Level 0 in 3D: the same three apples, traced as an outline in 3D space.
#[derive(Clone, Debug)]
pub struct Apple3dRound {
    pub tracer: Apple3dTracer,
    pub done: u32,
    pub scores: Vec<f64>,
    pub accuracies: Vec<f64>,
    pub coverages: Vec<f64>,
    pub pause: f64,
    pub points: i64,
}

impl Apple3dRound {
    fn complete(&mut self) -> GameEvent {
        let score = self.tracer.score();
        self.scores.push(score);
        self.accuracies.push(self.tracer.accuracy());
        self.coverages.push(self.tracer.coverage());
        self.points += (score * 100.0).round() as i64;
        self.done += 1;
        self.pause = APPLE_PAUSE;
        GameEvent::Apple3dDone { score }
    }
}

#[derive(Clone, Debug)]
pub enum Mode {
    Apple(AppleRound),
    /// Level 0 in 3D (see [`apple3d`]).
    Apple3d(Box<Apple3dRound>),
    Pnf(PnfRound),
    /// Levels 1-2 in 3D: true 3D positions and collision (see [`crate::pnf3d`]).
    Pnf3d(Box<Round3d>),
    /// Level 2 reach games in 3D (tabletop sliding, supine lift).
    Reach(Box<ReachRound>),
}

#[derive(Clone, Debug)]
pub struct Game {
    pub level: GameLevel,
    pub side: Side,
    pub mode: Mode,
    pub stage: Stage,
    pub elapsed: f64,
    pub max_elevation: f64,
    /// The simulator drove this round at some point: show it, never save it.
    pub practice: bool,
}

impl Game {
    pub fn new(
        level: GameLevel,
        side: Side,
        max_abduction_deg: Option<f64>,
        reps: u32,
        bombs: bool,
        seed: u64,
    ) -> Self {
        let mode = match level {
            GameLevel::AppleTrace => {
                let (center, radius) = apple_geometry(max_abduction_deg, side);
                Mode::Apple(AppleRound {
                    tracer: AppleTracer::new(apple_path(center, radius)),
                    done: 0,
                    scores: Vec::new(),
                    accuracies: Vec::new(),
                    coverages: Vec::new(),
                    pause: 0.0,
                    points: 0,
                })
            }
            _ => Mode::Pnf(PnfRound::new(
                level,
                side,
                reach_from_rom(max_abduction_deg),
                reps,
                bombs,
                seed,
            )),
        };
        Self {
            level,
            side,
            mode,
            stage: Stage::Countdown(COUNTDOWN),
            elapsed: 0.0,
            max_elevation: 0.0,
            practice: false,
        }
    }

    /// Levels 1-2 played in 3D: D1 or D2 flexion, with the reach sized to the
    /// patient's abduction range exactly like the 2D game. Scoring, stars,
    /// unlocking and saving use the same session fields as the 2D game.
    pub fn new_3d(
        level: GameLevel,
        side: Side,
        max_abduction_deg: Option<f64>,
        reps: u32,
        rotation: Option<RotationRule>,
    ) -> Self {
        let pattern = if level == GameLevel::PnfD1 {
            PnfPattern::D1Flexion
        } else {
            PnfPattern::D2Flexion
        };
        let config = PnfConfig {
            reach: reach_from_rom(max_abduction_deg),
            reps,
            rotation,
            ..PnfConfig::new(pattern, side)
        };
        Self {
            level,
            side,
            mode: Mode::Pnf3d(Box::new(Round3d::new(config))),
            stage: Stage::Countdown(COUNTDOWN),
            elapsed: 0.0,
            max_elevation: 0.0,
            practice: false,
        }
    }

    /// A level 2 reach game (tabletop sliding or supine lift) in 3D.
    pub fn new_reach(
        level: GameLevel,
        side: Side,
        max_abduction_deg: Option<f64>,
        reps: u32,
    ) -> Self {
        let kind = match level {
            GameLevel::Supine => ReachKind::Supine,
            GameLevel::Isometric => ReachKind::Isometric,
            GameLevel::AntiGravity => ReachKind::AntiGravity,
            GameLevel::Functional => ReachKind::Functional,
            _ => ReachKind::Tabletop,
        };
        Self {
            level,
            side,
            mode: Mode::Reach(Box::new(ReachRound::new(
                kind,
                side,
                max_abduction_deg,
                reps,
            ))),
            stage: Stage::Countdown(COUNTDOWN),
            elapsed: 0.0,
            max_elevation: 0.0,
            practice: false,
        }
    }

    /// Level 0 played in 3D: three apples, each an outline in 3D space.
    pub fn new_apple_3d(side: Side, max_abduction_deg: Option<f64>) -> Self {
        Self {
            level: GameLevel::AppleTrace,
            side,
            mode: Mode::Apple3d(Box::new(Apple3dRound {
                tracer: Apple3dTracer::new(apple3d_path(side, max_abduction_deg)),
                done: 0,
                scores: Vec::new(),
                accuracies: Vec::new(),
                coverages: Vec::new(),
                pause: 0.0,
                points: 0,
            })),
            stage: Stage::Countdown(COUNTDOWN),
            elapsed: 0.0,
            max_elevation: 0.0,
            practice: false,
        }
    }

    /// One step of a 3D apple round. `hand` is `None` when the arm is not
    /// tracked: the clock stops and nothing is traced.
    pub fn update_apple_3d(
        &mut self,
        hand: Option<Hand>,
        elevation_deg: f64,
        dt: f64,
    ) -> Vec<GameEvent> {
        let mut events = Vec::new();
        match self.stage {
            Stage::Finished => return events,
            Stage::Countdown(left) => {
                let left = left - dt;
                if left <= 0.0 {
                    self.stage = Stage::Playing;
                    events.push(GameEvent::Go);
                } else {
                    self.stage = Stage::Countdown(left);
                }
                return events;
            }
            Stage::Playing => {}
        }
        let Mode::Apple3d(round) = &mut self.mode else {
            return events;
        };
        let mut finished = false;
        if round.pause > 0.0 {
            // The short pause between apples runs on the wall clock.
            self.elapsed += dt;
            round.pause -= dt;
            if round.pause <= 0.0 {
                if round.done >= APPLES_PER_ROUND {
                    finished = true;
                } else {
                    round.tracer = Apple3dTracer::new(round.tracer.path.clone());
                }
            }
        } else if let Some(hand) = hand {
            self.elapsed += dt;
            if elevation_deg.is_finite() {
                self.max_elevation = self.max_elevation.max(elevation_deg);
            }
            for e in round.tracer.update(hand.pos, dt) {
                match e {
                    TraceEvent::Started => events.push(GameEvent::TraceStarted),
                    TraceEvent::Milestone(m) => events.push(GameEvent::TraceMilestone(m)),
                    TraceEvent::Completed => events.push(round.complete()),
                }
            }
        }
        if finished {
            self.finish(&mut events);
        }
        events
    }

    /// One step of a reach round. `hand` is `None` when the arm is not tracked.
    pub fn update_reach(
        &mut self,
        hand: Option<Hand>,
        elevation_deg: f64,
        dt: f64,
    ) -> Vec<GameEvent> {
        let mut events = Vec::new();
        match self.stage {
            Stage::Finished => return events,
            Stage::Countdown(left) => {
                let left = left - dt;
                if left <= 0.0 {
                    self.stage = Stage::Playing;
                    events.push(GameEvent::Go);
                } else {
                    self.stage = Stage::Countdown(left);
                }
                return events;
            }
            Stage::Playing => {}
        }
        // The clock only runs while the arm is tracked.
        if hand.is_some() {
            self.elapsed += dt;
            if elevation_deg.is_finite() {
                self.max_elevation = self.max_elevation.max(elevation_deg);
            }
        }
        let mut finished = false;
        if let Mode::Reach(round) = &mut self.mode {
            for e in round.update(hand, dt) {
                match e {
                    ReachEvent::TargetHit { .. } => events.push(GameEvent::TargetReached),
                    ReachEvent::TargetMissed { .. } => {}
                    ReachEvent::RepDone { clean } => {
                        events.push(GameEvent::RepDone { clean, combo: 0 })
                    }
                    ReachEvent::Finished => finished = true,
                }
            }
        }
        if finished {
            self.finish(&mut events);
        }
        events
    }

    /// One step of a 3D round. `frame` is `None` whenever tracking is
    /// unavailable (sensor gap, no calibration): nothing is scored then.
    /// Returns the game events and the raw 3D round events.
    pub fn update_3d(
        &mut self,
        frame: Option<Frame>,
        elevation_deg: f64,
        dt: f64,
    ) -> (Vec<GameEvent>, Vec<Pnf3dEvent>) {
        let mut events = Vec::new();
        let mut raw = Vec::new();
        match self.stage {
            Stage::Finished => return (events, raw),
            Stage::Countdown(left) => {
                let left = left - dt;
                if left <= 0.0 {
                    self.stage = Stage::Playing;
                    events.push(GameEvent::Go);
                } else {
                    self.stage = Stage::Countdown(left);
                }
                return (events, raw);
            }
            Stage::Playing => {}
        }
        self.elapsed += dt;
        if elevation_deg.is_finite() {
            self.max_elevation = self.max_elevation.max(elevation_deg);
        }
        let mut finished = false;
        if let Mode::Pnf3d(round) = &mut self.mode {
            for e in round.update(frame, dt) {
                match &e {
                    Pnf3dEvent::RepStarted(n) => events.push(GameEvent::RepStarted(*n)),
                    Pnf3dEvent::Sliced { pos, kind } => events.push(GameEvent::FruitSliced {
                        pos: [pos.x, pos.z],
                        kind: *kind,
                        clean: true,
                    }),
                    Pnf3dEvent::ReachedTop => events.push(GameEvent::ReachedTop),
                    Pnf3dEvent::RepScored(rep) => events.push(GameEvent::RepDone {
                        clean: rep.reached_top && rep.fruits_sliced == rep.fruits_total,
                        combo: 0,
                    }),
                    Pnf3dEvent::Finished => finished = true,
                    Pnf3dEvent::RepDiscarded | Pnf3dEvent::TrackingLost => {}
                }
                raw.push(e);
            }
        }
        if finished {
            self.finish(&mut events);
        }
        (events, raw)
    }

    pub fn points(&self) -> i64 {
        match &self.mode {
            Mode::Apple(a) => a.points,
            Mode::Pnf(r) => r.points,
            Mode::Pnf3d(r) => r.points,
            Mode::Reach(r) => r.points,
            Mode::Apple3d(a) => a.points,
        }
    }

    pub fn score_percent(&self) -> f64 {
        let fraction = match &self.mode {
            Mode::Apple(a) => a.scores.iter().sum::<f64>() / f64::from(APPLES_PER_ROUND),
            Mode::Pnf(r) => r.score_fraction(),
            Mode::Pnf3d(r) => r.spatial_fraction(),
            Mode::Reach(r) => r.score_fraction(),
            Mode::Apple3d(a) => a.scores.iter().sum::<f64>() / f64::from(APPLES_PER_ROUND),
        };
        (fraction * 100.0).clamp(0.0, 100.0)
    }

    /// Score rounded to 0.1 %: the value that is saved and shown, and the one
    /// stars and unlocking use, so every screen agrees at the 60/80/90 % lines.
    pub fn final_score(&self) -> f64 {
        (self.score_percent() * 10.0).round() / 10.0
    }

    pub fn stars(&self) -> u8 {
        stars_for(self.final_score())
    }

    fn finish(&mut self, events: &mut Vec<GameEvent>) {
        self.stage = Stage::Finished;
        events.push(GameEvent::Finished {
            score: self.final_score(),
            stars: self.stars(),
        });
    }

    fn complete_apple(round: &mut AppleRound, events: &mut Vec<GameEvent>) {
        let score = round.tracer.score();
        round.scores.push(score);
        round.accuracies.push(round.tracer.accuracy());
        round.coverages.push(round.tracer.coverage());
        round.points += (score * 100.0).round() as i64;
        round.done += 1;
        round.pause = APPLE_PAUSE;
        events.push(GameEvent::AppleSliced {
            center: round.tracer.path.center,
            radius: round.tracer.path.radius,
            score,
        });
    }

    /// Give up on the current apple (Level 0) or end the round early (Levels 1-2).
    pub fn skip(&mut self) -> Vec<GameEvent> {
        let mut events = Vec::new();
        if self.stage == Stage::Finished {
            return events;
        }
        match &mut self.mode {
            Mode::Apple(round) if round.pause <= 0.0 => {
                Self::complete_apple(round, &mut events);
                if round.done >= APPLES_PER_ROUND {
                    self.finish(&mut events);
                }
            }
            Mode::Apple(_) => {}
            Mode::Apple3d(round) if round.pause <= 0.0 => {
                events.push(round.complete());
                if round.done >= APPLES_PER_ROUND {
                    self.finish(&mut events);
                }
            }
            Mode::Apple3d(_) => {}
            Mode::Pnf(_) | Mode::Pnf3d(_) | Mode::Reach(_) => self.finish(&mut events),
        }
        events
    }

    /// The hand was not followed for a while (pause or sensor dropout): the
    /// next sample starts a new stroke rather than a slice across the gap.
    pub fn interrupt(&mut self) {
        // The apple tracer only tests single hand positions, never segments.
        match &mut self.mode {
            Mode::Pnf(round) => round.interrupt(),
            Mode::Pnf3d(round) => round.interrupt(),
            Mode::Reach(round) => round.interrupt(),
            Mode::Apple(_) | Mode::Apple3d(_) => {}
        }
    }

    pub fn update(&mut self, hand: Pt, elevation_deg: f64, dt: f64) -> Vec<GameEvent> {
        let mut events = Vec::new();
        match self.stage {
            Stage::Finished => return events,
            Stage::Countdown(left) => {
                let left = left - dt;
                if left <= 0.0 {
                    self.stage = Stage::Playing;
                    events.push(GameEvent::Go);
                } else {
                    self.stage = Stage::Countdown(left);
                }
                return events;
            }
            Stage::Playing => {}
        }
        self.elapsed += dt;
        if elevation_deg.is_finite() {
            self.max_elevation = self.max_elevation.max(elevation_deg);
        }
        let mut finished = false;
        match &mut self.mode {
            Mode::Apple(round) => {
                if round.pause > 0.0 {
                    round.pause -= dt;
                    if round.pause <= 0.0 {
                        if round.done >= APPLES_PER_ROUND {
                            finished = true;
                        } else {
                            round.tracer = AppleTracer::new(round.tracer.path.clone());
                        }
                    }
                } else {
                    for e in round.tracer.update(hand, dt) {
                        match e {
                            TraceEvent::Started => events.push(GameEvent::TraceStarted),
                            TraceEvent::Milestone(m) => events.push(GameEvent::TraceMilestone(m)),
                            TraceEvent::Completed => Self::complete_apple(round, &mut events),
                        }
                    }
                }
            }
            Mode::Pnf3d(_) | Mode::Reach(_) | Mode::Apple3d(_) => {}
            Mode::Pnf(round) => {
                for e in round.update(hand, dt) {
                    events.push(match e {
                        PnfEvent::RepStarted(n) => GameEvent::RepStarted(n),
                        PnfEvent::Sliced { pos, kind, clean } => {
                            GameEvent::FruitSliced { pos, kind, clean }
                        }
                        PnfEvent::Bomb(p) => GameEvent::BombHit(p),
                        PnfEvent::ReachedTop => GameEvent::ReachedTop,
                        PnfEvent::RepDone { clean, combo } => GameEvent::RepDone { clean, combo },
                        PnfEvent::Finished => {
                            finished = true;
                            continue;
                        }
                    });
                }
            }
        }
        if finished {
            self.finish(&mut events);
        }
        events
    }

    pub fn to_session(&self, patient: &Patient, recorded_at: DateTime<Utc>) -> GameSession {
        let (reps, clean_reps, bombs_hit, max_combo, accuracy, completion) = match &self.mode {
            Mode::Apple(a) => {
                let n = f64::from(APPLES_PER_ROUND);
                (
                    a.done,
                    a.scores.iter().filter(|s| **s >= 0.9).count() as u32,
                    0,
                    0,
                    a.accuracies.iter().sum::<f64>() / n * 100.0,
                    a.coverages.iter().sum::<f64>() / n * 100.0,
                )
            }
            Mode::Apple3d(a) => {
                let n = f64::from(APPLES_PER_ROUND);
                (
                    a.done,
                    a.scores.iter().filter(|s| **s >= 0.9).count() as u32,
                    0,
                    0,
                    a.accuracies.iter().sum::<f64>() / n * 100.0,
                    a.coverages.iter().sum::<f64>() / n * 100.0,
                )
            }
            Mode::Pnf(r) => (
                r.rep_scores.len() as u32,
                r.clean_reps,
                r.bombs_hit,
                r.max_combo,
                r.session_accuracy() * 100.0,
                r.rep_scores.len() as f64 / f64::from(r.reps_total) * 100.0,
            ),
            Mode::Reach(r) => {
                let total = f64::from(r.total_targets());
                (
                    r.rep,
                    r.clean_reps,
                    0,
                    0,
                    f64::from(r.hits) / total * 100.0,
                    f64::from(r.rep) / f64::from(r.reps) * 100.0,
                )
            }
            Mode::Pnf3d(r) => {
                let n = r.results.len().max(1) as f64;
                (
                    r.scored_reps(),
                    r.results
                        .iter()
                        .filter(|x| x.reached_top && x.fruits_sliced == x.fruits_total)
                        .count() as u32,
                    0,
                    0,
                    r.results.iter().map(|x| x.within_tolerance).sum::<f64>() / n
                        * 100.0
                        * if r.results.is_empty() { 0.0 } else { 1.0 },
                    f64::from(r.scored_reps()) / f64::from(r.config.reps) * 100.0,
                )
            }
        };
        GameSession {
            id: new_id("game"),
            patient_id: patient.id.clone(),
            patient_name: patient.name.clone(),
            side: self.side,
            level: self.level,
            score_percent: self.final_score(),
            points: self.points(),
            stars: self.stars(),
            reps,
            clean_reps,
            bombs_hit,
            max_combo,
            accuracy_percent: (accuracy * 10.0).round() / 10.0,
            completion_percent: (completion * 10.0).round() / 10.0,
            duration_seconds: (self.elapsed * 10.0).round() / 10.0,
            max_elevation_deg: (self.max_elevation * 10.0).round() / 10.0,
            recorded_at: Some(recorded_at),
            source: SOURCE_DESKTOP.to_string(),
            plan_item_id: None,
            assistance_mode: None,
        }
    }
}

pub fn best_score(games: &[&GameSession], level: GameLevel) -> Option<f64> {
    games
        .iter()
        .filter(|g| g.level == level)
        .map(|g| g.score_percent)
        .fold(None, |best, s| Some(best.map_or(s, |b: f64| b.max(s))))
}

/// A level unlocks once the previous level scored at least 80%.
pub fn is_unlocked(games: &[&GameSession], level: GameLevel, physio_override: bool) -> bool {
    physio_override
        || level
            .previous()
            .is_none_or(|prev| best_score(games, prev).is_some_and(|s| s >= UNLOCK_SCORE_PERCENT))
}

/// Consecutive local days with at least one game, ending today (or yesterday).
pub fn streak_days(games: &[&GameSession], today: NaiveDate) -> u32 {
    let days: BTreeSet<NaiveDate> = games
        .iter()
        .filter_map(|g| g.recorded_at)
        .map(|t| t.with_timezone(&Local).date_naive())
        .collect();
    let mut day = if days.contains(&today) {
        today
    } else {
        match today.pred_opt() {
            Some(d) => d,
            None => return 0,
        }
    };
    let mut streak = 0;
    while days.contains(&day) {
        streak += 1;
        match day.pred_opt() {
            Some(d) => day = d,
            None => break,
        }
    }
    streak
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::TimeZone;

    fn session(level: GameLevel, score: f64, when: DateTime<Utc>) -> GameSession {
        GameSession {
            id: new_id("g"),
            patient_id: "p".into(),
            patient_name: "P".into(),
            side: Side::Right,
            level,
            score_percent: score,
            points: 0,
            stars: stars_for(score),
            reps: 1,
            clean_reps: 0,
            bombs_hit: 0,
            max_combo: 0,
            accuracy_percent: 0.0,
            completion_percent: 0.0,
            duration_seconds: 0.0,
            max_elevation_deg: 0.0,
            recorded_at: Some(when),
            source: "test".into(),
            plan_item_id: None,
            assistance_mode: None,
        }
    }

    #[test]
    fn a_3d_apple_round_becomes_a_level_0_session_and_a_gap_stops_the_clock() {
        let mut game = Game::new_apple_3d(Side::Right, Some(120.0));
        game.update_apple_3d(None, 0.0, 3.1);
        assert_eq!(game.stage, Stage::Playing);
        for _ in 0..100 {
            game.update_apple_3d(None, 0.0, 0.1);
        }
        assert_eq!(game.elapsed, 0.0, "no tracking, no clock");
        let mut finished = false;
        for _ in 0..APPLES_PER_ROUND {
            let Mode::Apple3d(round) = &game.mode else {
                unreachable!()
            };
            let points = round.tracer.path.points.clone();
            for p in points {
                game.update_apple_3d(Hand::from_wrist(p), 50.0, 0.05);
            }
            // Wait out the pause between apples.
            for _ in 0..40 {
                if game
                    .update_apple_3d(None, 0.0, 0.05)
                    .iter()
                    .any(|e| matches!(e, GameEvent::Finished { .. }))
                {
                    finished = true;
                }
            }
        }
        assert!(finished && game.stage == Stage::Finished);
        let session = game.to_session(&patient(), Utc::now());
        assert_eq!(session.level, GameLevel::AppleTrace);
        assert_eq!(session.reps, APPLES_PER_ROUND);
        assert!(session.score_percent > 90.0, "{}", session.score_percent);
        assert_eq!(session.max_elevation_deg, 50.0);
    }

    #[test]
    fn a_reach_round_becomes_a_session_with_its_own_level_and_honest_fields() {
        let mut game = Game::new_reach(GameLevel::Supine, Side::Right, Some(120.0), 1);
        game.update_reach(None, 0.0, 3.1);
        assert_eq!(game.stage, Stage::Playing);
        let Mode::Reach(round) = &game.mode else {
            unreachable!()
        };
        let dirs: Vec<_> = round.targets.iter().map(|t| t.dir).collect();
        for dir in dirs {
            for _ in 0..30 {
                game.update_reach(Hand::from_wrist(dir.scale(0.9)), 70.0, 0.05);
            }
        }
        assert_eq!(game.stage, Stage::Finished);
        let patient = patient();
        let session = game.to_session(&patient, Utc::now());
        assert_eq!(session.level, GameLevel::Supine);
        assert_eq!(
            (session.reps, session.clean_reps, session.bombs_hit),
            (1, 1, 0)
        );
        assert!((session.score_percent - 100.0).abs() < 1e-9);
        assert_eq!(session.max_elevation_deg, 70.0);
    }

    #[test]
    fn a_sensor_gap_does_not_run_the_reach_clock_or_the_duration() {
        let mut game = Game::new_reach(GameLevel::Tabletop, Side::Left, None, 1);
        game.update_reach(None, 0.0, 3.1);
        for _ in 0..100 {
            game.update_reach(None, 0.0, 0.1);
        }
        assert_eq!(game.elapsed, 0.0);
        assert_eq!(game.score_percent(), 0.0);
    }

    #[test]
    fn unlocks_follow_eighty_percent_rule() {
        let now = Utc::now();
        let low = session(GameLevel::AppleTrace, 79.9, now);
        let high = session(GameLevel::AppleTrace, 80.0, now);
        assert!(is_unlocked(&[], GameLevel::AppleTrace, false));
        assert!(!is_unlocked(&[&low], GameLevel::PnfD1, false));
        assert!(is_unlocked(&[&low, &high], GameLevel::PnfD1, false));
        assert!(!is_unlocked(&[&high], GameLevel::PnfD2, false));
        assert!(is_unlocked(&[], GameLevel::PnfD2, true));
    }

    #[test]
    fn streak_counts_consecutive_local_days() {
        let today = Local::now().date_naive();
        let at = |days_ago: i64| {
            let d = today - chrono::Duration::days(days_ago);
            Local
                .from_local_datetime(&d.and_hms_opt(12, 0, 0).unwrap())
                .unwrap()
                .with_timezone(&Utc)
        };
        let g: Vec<GameSession> = [0, 1, 2, 4]
            .into_iter()
            .map(|d| session(GameLevel::AppleTrace, 50.0, at(d)))
            .collect();
        let refs: Vec<&GameSession> = g.iter().collect();
        assert_eq!(streak_days(&refs, today), 3);
        assert_eq!(
            streak_days(&refs[1..], today),
            2,
            "yesterday keeps the streak alive"
        );
        assert_eq!(streak_days(&refs[3..], today), 0);
    }

    #[test]
    fn stars_and_geometry_are_sane() {
        assert_eq!(stars_for(95.0), 3);
        assert_eq!(stars_for(80.0), 2);
        assert_eq!(stars_for(61.0), 1);
        assert_eq!(stars_for(10.0), 0);
        for rom in [None, Some(30.0), Some(90.0), Some(170.0)] {
            for side in [Side::Left, Side::Right] {
                let (c, r) = apple_geometry(rom, side);
                assert!(dist(c, [0.0, 0.0]) + r <= 0.93, "apple stays reachable");
                assert!(c[0] * side.sign() > 0.0, "apple on the measured side");
            }
        }
        assert!(reach_from_rom(Some(40.0)) < reach_from_rom(Some(150.0)));
    }

    #[test]
    fn apple_round_completes_after_three_apples() {
        let mut game = Game::new(GameLevel::AppleTrace, Side::Right, Some(110.0), 8, true, 1);
        let mut events = game.update([0.0, 0.0], 0.0, 3.1);
        assert!(events.contains(&GameEvent::Go));
        for _ in 0..APPLES_PER_ROUND {
            let pts = match &game.mode {
                Mode::Apple(a) => a.tracer.path.points.clone(),
                Mode::Pnf(_) | Mode::Pnf3d(_) | Mode::Reach(_) | Mode::Apple3d(_) => unreachable!(),
            };
            for p in &pts {
                events.extend(game.update(*p, 70.0, 0.1));
            }
            events.extend(game.update(pts[pts.len() - 1], 70.0, 0.1));
            for _ in 0..20 {
                events.extend(game.update(pts[0], 70.0, 0.1));
            }
        }
        assert_eq!(game.stage, Stage::Finished);
        assert!(
            events
                .iter()
                .any(|e| matches!(e, GameEvent::Finished { stars: 3, .. }))
        );
        let patient = Patient {
            id: "p1".into(),
            name: "Pat".into(),
            code: "PT-1".into(),
            arm: None,
            affected_side: None,
            updated_at: None,
        };
        let s = game.to_session(&patient, Utc::now());
        assert_eq!(s.reps, 3);
        assert!(s.score_percent > 90.0);
        assert_eq!(s.max_elevation_deg, 70.0);
    }

    #[test]
    fn skipping_ends_pnf_round_with_partial_score() {
        let mut game = Game::new(GameLevel::PnfD1, Side::Left, None, 8, false, 2);
        game.update([0.0, 0.0], 0.0, 3.1);
        let events = game.skip();
        assert!(matches!(
            events.last(),
            Some(GameEvent::Finished { stars: 0, .. })
        ));
        assert_eq!(game.score_percent(), 0.0);
    }

    #[test]
    fn star_thresholds_are_inclusive_at_sixty_eighty_and_ninety_percent() {
        for (score, stars) in [
            (f64::NAN, 0),
            (0.0, 0),
            (60.0f64.next_down(), 0),
            (60.0, 1),
            (UNLOCK_SCORE_PERCENT.next_down(), 1),
            (UNLOCK_SCORE_PERCENT, 2),
            (90.0f64.next_down(), 2),
            (90.0, 3),
            (100.0, 3),
        ] {
            assert_eq!(stars_for(score), stars, "{score}%");
        }
        assert_eq!(
            UNLOCK_SCORE_PERCENT, 80.0,
            "two stars is exactly the score that unlocks the next level"
        );
    }

    #[test]
    fn saved_score_stars_and_unlock_agree_at_the_rounding_boundary() {
        let mut game = Game::new(GameLevel::AppleTrace, Side::Right, None, 8, true, 1);
        if let Mode::Apple(round) = &mut game.mode {
            round.scores = vec![0.7996; APPLES_PER_ROUND as usize];
            round.done = APPLES_PER_ROUND;
        }
        assert!(
            game.score_percent() < UNLOCK_SCORE_PERCENT,
            "raw score {}",
            game.score_percent()
        );
        let s = game.to_session(&patient(), Utc::now());
        assert_eq!(s.score_percent, 80.0, "saved rounded to 0.1 %");
        assert_eq!(
            s.stars,
            stars_for(s.score_percent),
            "the saved stars match the saved score"
        );
        assert_eq!(game.stars(), 2, "the result screen and level menu agree");
        assert!(
            is_unlocked(&[&s], GameLevel::PnfD1, false),
            "a saved 80 % unlocks level 1"
        );
    }

    #[test]
    fn streak_ignores_undated_games_and_counts_a_busy_day_once() {
        let today = NaiveDate::from_ymd_opt(2026, 3, 18).unwrap();
        let at = |days_ago: i64, hour: u32| {
            let d = today - chrono::Duration::days(days_ago);
            Some(
                Local
                    .from_local_datetime(&d.and_hms_opt(hour, 0, 0).unwrap())
                    .single()
                    .expect("unambiguous local time")
                    .with_timezone(&Utc),
            )
        };
        let game = |level, when: Option<DateTime<Utc>>| GameSession {
            recorded_at: when,
            ..session(level, 70.0, Utc::now())
        };
        let games = [
            game(GameLevel::AppleTrace, at(0, 8)),
            game(GameLevel::PnfD1, at(0, 12)),
            game(GameLevel::PnfD2, at(0, 21)),
            game(GameLevel::AppleTrace, at(1, 9)),
            game(GameLevel::PnfD1, at(1, 18)),
            game(GameLevel::AppleTrace, None),
            game(GameLevel::PnfD1, None),
            game(GameLevel::AppleTrace, at(3, 10)),
        ];
        let refs: Vec<&GameSession> = games.iter().collect();
        assert_eq!(
            streak_days(&refs, today),
            2,
            "five games over today and yesterday make a 2-day streak"
        );
        assert_eq!(streak_days(&refs[5..7], today), 0, "undated games only");
        assert_eq!(
            streak_days(&[&games[3], &games[5], &games[6]], today),
            1,
            "undated games do not count as playing today"
        );
        assert_eq!(
            streak_days(&[], NaiveDate::MIN),
            0,
            "no day before the first date"
        );
    }

    fn patient() -> Patient {
        Patient {
            id: "p1".into(),
            name: "Pat".into(),
            code: "PT-1".into(),
            arm: None,
            affected_side: None,
            updated_at: None,
        }
    }

    #[test]
    fn a_pause_or_sensor_dropout_never_becomes_one_long_slice() {
        let mut game = Game::new(GameLevel::PnfD2, Side::Right, Some(150.0), 2, false, 11);
        assert!(game.update([0.0, 0.0], 40.0, 3.1).contains(&GameEvent::Go));
        let path = match &game.mode {
            Mode::Pnf(round) => round.path,
            Mode::Apple(_) | Mode::Pnf3d(_) | Mode::Reach(_) | Mode::Apple3d(_) => {
                unreachable!("level 2 is a 2D PNF round")
            }
        };
        assert!(
            game.update(path.start, 40.0, 0.05)
                .contains(&GameEvent::RepStarted(1))
        );
        let clean_slices = |events: &[GameEvent]| {
            events
                .iter()
                .filter(|e| matches!(e, GameEvent::FruitSliced { clean: true, .. }))
                .count()
        };
        let mut joined = game.clone();
        assert_eq!(
            clean_slices(&joined.update(path.end, 120.0, 0.05)),
            3,
            "joined across the gap, one jump to the top cuts every fruit cleanly"
        );

        // Paused (or no sensor data) at the basket while the hand moves to the top.
        game.interrupt();
        let events = game.update(path.end, 120.0, 0.05);
        assert!(
            !events
                .iter()
                .any(|e| matches!(e, GameEvent::FruitSliced { .. })),
            "nothing is sliced across the gap: {events:?}"
        );
        assert!(
            events.contains(&GameEvent::ReachedTop),
            "the hand did reach the top"
        );
    }

    #[test]
    fn pnf_level_plays_through_the_game_loop_to_a_saved_session() {
        let mut game = Game::new(GameLevel::PnfD2, Side::Right, Some(150.0), 2, false, 11);
        assert!(
            game.update([0.0, 0.0], 40.0, 1.0).is_empty(),
            "countdown still running"
        );
        assert_eq!(game.stage, Stage::Countdown(2.0));
        assert!(game.update([0.0, 0.0], 40.0, 2.5).contains(&GameEvent::Go));
        assert_eq!(
            game.max_elevation, 0.0,
            "the countdown does not count elevation"
        );
        let path = match &game.mode {
            Mode::Pnf(round) => round.path,
            Mode::Apple(_) | Mode::Pnf3d(_) | Mode::Reach(_) | Mode::Apple3d(_) => {
                unreachable!("level 2 is a 2D PNF round")
            }
        };
        let mut events = Vec::new();
        for _ in 0..2 {
            events.extend(game.update(path.start, 100.0, 0.05));
            for i in 0..=60 {
                // Sensor glitches must not count as shoulder elevation.
                let glitch = if i % 2 == 0 { f64::NAN } else { f64::INFINITY };
                events.extend(game.update(path.point(f64::from(i) / 60.0), glitch, 0.05));
            }
            events.extend(game.update(path.end, 120.0, 0.05));
            for i in 0..=30 {
                events.extend(game.update(
                    lerp(path.end, path.start, f64::from(i) / 30.0),
                    100.0,
                    0.05,
                ));
            }
        }
        assert_eq!(game.stage, Stage::Finished);
        let count = |pred: fn(&GameEvent) -> bool| events.iter().filter(|e| pred(e)).count();
        assert_eq!(count(|e| matches!(e, GameEvent::RepStarted(_))), 2);
        assert_eq!(
            count(|e| matches!(e, GameEvent::FruitSliced { clean: true, .. })),
            6,
            "every fruit sliced cleanly"
        );
        assert_eq!(count(|e| matches!(e, GameEvent::ReachedTop)), 2);
        assert!(events.contains(&GameEvent::RepDone {
            clean: true,
            combo: 2
        }));
        assert!(
            events
                .iter()
                .any(|e| matches!(e, GameEvent::Finished { stars: 3, .. })),
            "finished with three stars"
        );

        let s = game.to_session(&patient(), Utc::now());
        assert_eq!(
            (
                s.level,
                s.side,
                s.reps,
                s.clean_reps,
                s.bombs_hit,
                s.max_combo
            ),
            (GameLevel::PnfD2, Side::Right, 2, 2, 0, 2)
        );
        assert_eq!(s.completion_percent, 100.0);
        assert!(s.score_percent >= 95.0, "score {}", s.score_percent);
        assert!(
            s.accuracy_percent >= 95.0,
            "accuracy {}",
            s.accuracy_percent
        );
        assert_eq!(
            s.max_elevation_deg, 120.0,
            "non-finite elevation samples are ignored"
        );
        assert_eq!(s.points, game.points());
        assert_eq!(
            (s.patient_id.as_str(), s.source.as_str()),
            ("p1", SOURCE_DESKTOP)
        );
        assert!(s.duration_seconds > 0.0);

        assert!(
            game.update(path.start, 170.0, 0.05).is_empty(),
            "a finished game ignores input"
        );
        assert!(game.skip().is_empty(), "nothing to skip after the round");
        assert_eq!(game.max_elevation, 120.0);
    }

    #[test]
    fn skipping_apples_scores_partial_tracing_and_waits_for_the_pause() {
        let mut game = Game::new(GameLevel::AppleTrace, Side::Left, None, 8, true, 4);
        assert!(game.update([0.0, 0.0], 0.0, 3.1).contains(&GameEvent::Go));
        let pts = match &game.mode {
            Mode::Apple(round) => round.tracer.path.points.clone(),
            Mode::Pnf(_) | Mode::Pnf3d(_) | Mode::Reach(_) | Mode::Apple3d(_) => {
                unreachable!("level 0 is the apple")
            }
        };
        for p in &pts[..pts.len() / 4] {
            game.update(*p, 60.0, 0.1);
        }
        let events = game.skip();
        let score = match events.as_slice() {
            [GameEvent::AppleSliced { score, .. }] => *score,
            other => panic!("expected one sliced apple, got {other:?}"),
        };
        let (coverage, tracer_score) = match &game.mode {
            Mode::Apple(round) => (round.tracer.coverage(), round.tracer.score()),
            Mode::Pnf(_) | Mode::Pnf3d(_) | Mode::Reach(_) | Mode::Apple3d(_) => unreachable!(),
        };
        assert_eq!(
            score, tracer_score,
            "a skipped apple keeps its tracing score"
        );
        assert!(
            coverage > 0.15 && coverage < 0.5,
            "partial outline traced: {coverage}"
        );
        assert!(score > 0.0 && score < 0.8, "partial credit: {score}");
        assert!(
            game.skip().is_empty(),
            "skip is ignored while the next apple is coming"
        );

        for apple in 2..=APPLES_PER_ROUND {
            for _ in 0..15 {
                game.update([3.0, 3.0], 60.0, 0.1);
            }
            let events = game.skip();
            assert!(
                matches!(events.first(), Some(GameEvent::AppleSliced { score, .. }) if *score == 0.0),
                "untraced apple {apple} scores zero: {events:?}"
            );
            assert_eq!(
                events
                    .iter()
                    .any(|e| matches!(e, GameEvent::Finished { .. })),
                apple == APPLES_PER_ROUND,
                "the round ends after the last apple"
            );
        }
        assert_eq!(game.stage, Stage::Finished);
        let expected = score / f64::from(APPLES_PER_ROUND) * 100.0;
        assert!(
            (game.score_percent() - expected).abs() < 1e-9,
            "skipped apples count as zero: {} vs {expected}",
            game.score_percent()
        );
        assert_eq!(game.stars(), 0);
        let s = game.to_session(&patient(), Utc::now());
        assert_eq!(
            (s.level, s.side, s.reps, s.clean_reps),
            (GameLevel::AppleTrace, Side::Left, 3, 0)
        );
        assert!(
            s.completion_percent < 20.0,
            "completion {}",
            s.completion_percent
        );
        assert!(game.skip().is_empty(), "nothing to skip after the round");
    }

    fn frame3d(path: &crate::pnf3d::Trajectory, t: f64) -> Option<Frame> {
        let wrist = path.point(t);
        Some(Frame {
            wrist,
            blade_tip: wrist + path.tangent(t).scale(0.42),
            rotation_deg: None,
        })
    }

    /// One clean rep along the 3D path: dwell at the start, swipe, return.
    fn play_3d_rep(game: &mut Game, path: &crate::pnf3d::Trajectory) -> Vec<GameEvent> {
        let mut events = Vec::new();
        for _ in 0..8 {
            events.extend(game.update_3d(frame3d(path, 0.0), 50.0, 0.05).0);
        }
        for i in 1..=60 {
            let t = f64::from(i) / 60.0;
            events.extend(game.update_3d(frame3d(path, t), 80.0 + t * 40.0, 0.05).0);
        }
        for i in 1..=20 {
            let t = 1.0 - f64::from(i) / 20.0;
            events.extend(game.update_3d(frame3d(path, t), 60.0, 0.05).0);
        }
        events
    }

    #[test]
    fn a_3d_round_counts_down_scores_stars_and_saves_like_the_2d_game() {
        let mut game = Game::new_3d(GameLevel::PnfD2, Side::Right, Some(150.0), 2, None);
        let Mode::Pnf3d(round) = &game.mode else {
            unreachable!("level 2 in 3D");
        };
        let path = round.trajectory;
        assert_eq!(round.config.pattern, PnfPattern::D2Flexion);
        // The countdown does not score or count elevation.
        let (events, _) = game.update_3d(frame3d(&path, 0.0), 90.0, 1.0);
        assert!(events.is_empty() && matches!(game.stage, Stage::Countdown(_)));
        assert_eq!(game.max_elevation, 0.0);
        assert!(game.update_3d(None, 0.0, 3.0).0.contains(&GameEvent::Go));

        let mut events = play_3d_rep(&mut game, &path);
        events.extend(play_3d_rep(&mut game, &path));
        assert_eq!(game.stage, Stage::Finished);
        assert!(
            events
                .iter()
                .any(|e| matches!(e, GameEvent::Finished { stars: 3, .. })),
            "{events:?}"
        );
        assert!(game.final_score() > 90.0, "{}", game.final_score());
        assert_eq!(game.stars(), 3);
        assert!(game.max_elevation >= 120.0 - 1e-9, "elevation is tracked");
        let fruit = events
            .iter()
            .filter(|e| matches!(e, GameEvent::FruitSliced { .. }))
            .count();
        assert!(fruit >= 6, "fruit was sliced in 3D: {fruit}");

        let session = game.to_session(&patient(), Utc::now());
        assert_eq!(session.level, GameLevel::PnfD2);
        assert_eq!(
            (session.reps, session.clean_reps, session.bombs_hit),
            (2, 2, 0)
        );
        assert!((session.completion_percent - 100.0).abs() < 1e-9);
        assert!(session.accuracy_percent > 90.0);
        assert_eq!(session.score_percent, game.final_score());
    }

    #[test]
    fn a_3d_round_without_tracking_scores_nothing() {
        let mut game = Game::new_3d(GameLevel::PnfD1, Side::Left, None, 3, None);
        game.update_3d(None, 0.0, 3.1);
        assert_eq!(game.stage, Stage::Playing);
        for _ in 0..400 {
            game.interrupt();
            let (events, _) = game.update_3d(None, 0.0, 0.05);
            assert!(events.is_empty(), "{events:?}");
        }
        assert_eq!(
            (game.points(), game.final_score(), game.stars()),
            (0, 0.0, 0)
        );
        let session = game.to_session(&patient(), Utc::now());
        assert_eq!((session.reps, session.accuracy_percent), (0, 0.0));
        // Ending early finishes the round with no credit.
        assert!(matches!(
            game.skip().last(),
            Some(GameEvent::Finished { stars: 0, .. })
        ));
    }

    #[test]
    fn a_3d_round_uses_the_patients_range_for_its_reach_and_both_levels_pick_their_diagonal() {
        let full = Game::new_3d(GameLevel::PnfD1, Side::Right, Some(150.0), 5, None);
        let small = Game::new_3d(GameLevel::PnfD1, Side::Right, Some(60.0), 5, None);
        let (Mode::Pnf3d(a), Mode::Pnf3d(b)) = (&full.mode, &small.mode) else {
            unreachable!()
        };
        assert!(a.config.reach > b.config.reach);
        assert!(
            (a.trajectory.end - b.trajectory.end).length() > 0.1,
            "a smaller range shortens the diagonal"
        );
        assert_eq!(a.config.pattern, PnfPattern::D1Flexion);
        let d2 = Game::new_3d(GameLevel::PnfD2, Side::Left, None, 5, None);
        let Mode::Pnf3d(c) = &d2.mode else {
            unreachable!()
        };
        assert_eq!(
            (c.config.pattern, c.config.side),
            (PnfPattern::D2Flexion, Side::Left)
        );
    }

    /// One clean rep with the forearm turning toward supination by `peak` degrees.
    fn play_3d_rep_turning(game: &mut Game, path: &crate::pnf3d::Trajectory, peak: f64) {
        let frame = |t: f64| {
            let mut f = frame3d(path, t).expect("a frame");
            f.rotation_deg = Some(-peak * t);
            Some(f)
        };
        for _ in 0..8 {
            game.update_3d(frame(0.0), 50.0, 0.05);
        }
        for i in 1..=60 {
            game.update_3d(frame(f64::from(i) / 60.0), 90.0, 0.05);
        }
        for i in 1..=20 {
            game.update_3d(frame(1.0 - f64::from(i) / 20.0), 60.0, 0.05);
        }
    }

    #[test]
    fn forearm_rotation_assessment_is_optional_and_never_changes_the_score() {
        use crate::forearm::RotationDirection;
        let run = |rule: Option<RotationRule>, peak: f64| {
            let mut game = Game::new_3d(GameLevel::PnfD2, Side::Right, Some(150.0), 2, rule);
            let Mode::Pnf3d(round) = &game.mode else {
                unreachable!("3D round")
            };
            let path = round.trajectory;
            game.update_3d(None, 0.0, 3.1);
            for _ in 0..2 {
                play_3d_rep_turning(&mut game, &path, peak);
            }
            game
        };
        let rate = |g: &Game| match &g.mode {
            Mode::Pnf3d(r) => r.rotation_rate(),
            _ => unreachable!(),
        };
        let supination = RotationRule::placeholder(RotationDirection::Supination);
        let off = run(None, 40.0);
        let reached = run(Some(supination), 40.0);
        let too_little = run(Some(supination), 8.0);
        let wrong_way = run(
            Some(RotationRule::placeholder(RotationDirection::Pronation)),
            40.0,
        );

        assert_eq!(
            rate(&off),
            None,
            "rotation is not assessed unless asked for"
        );
        assert_eq!(rate(&reached), Some(1.0));
        assert_eq!(rate(&too_little), Some(0.0));
        assert_eq!(
            rate(&wrong_way),
            Some(0.0),
            "the wrong direction does not count"
        );
        // The spatial result is the same whatever happens to the forearm.
        for g in [&reached, &too_little, &wrong_way] {
            assert_eq!(g.final_score(), off.final_score());
            assert_eq!(g.points(), off.points());
            assert_eq!(g.stars(), off.stars());
            let (a, b) = (
                g.to_session(&patient(), Utc::now()),
                off.to_session(&patient(), Utc::now()),
            );
            assert_eq!(
                (
                    a.score_percent,
                    a.reps,
                    a.clean_reps,
                    a.accuracy_percent,
                    a.completion_percent
                ),
                (
                    b.score_percent,
                    b.reps,
                    b.clean_reps,
                    b.accuracy_percent,
                    b.completion_percent
                )
            );
        }
        assert!(
            off.final_score() > 90.0,
            "and a round without rotation plays normally"
        );
        // The repetitions carry both results.
        let Mode::Pnf3d(r) = &too_little.mode else {
            unreachable!()
        };
        let report = r.results[0].report(r.config.rotation.as_ref());
        assert!(report.spatial_ok, "the path and fruit were fine");
        assert!(
            report
                .rotation
                .expect("assessed")
                .1
                .starts_with("Not reached")
        );
    }
}
