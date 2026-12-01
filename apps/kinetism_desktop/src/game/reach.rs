//! 3D reach games: Level 2 (tabletop sliding, supine lift) and Level 3
//! (isometric hold, anti-gravity raise, functional reach).
//!
//! The player moves the hand to glowing targets around the shoulder. Only
//! segment *orientations* are measured (no IMU position), so a target is
//! either a direction (the shoulder-to-wrist direction is within a tolerance)
//! or, for functional tasks, a wrist position chained from the two segment
//! directions. The hand must stay on the target for a hold time. There are no
//! bombs, the per-target time limit is generous, and nothing is claimed about
//! force or strength. A sensor dropout pauses the clock instead of failing a
//! target.
//!
//! - Tabletop sliding: the arm rests on a table, so gravity does little of the
//!   work. Targets sweep forward-to-side along one constant-height arc.
//! - Supine: lying on the back, the arm lifts forward in an arc. Calibrate
//!   lying down so "rest" is the arm by the side.
//! - Isometric hold: keep the arm still on one target for several seconds.
//!   This measures how long the position is held, not force.
//! - Anti-gravity raise: seated, lift the arm out to the side against gravity.
//! - Functional reach: everyday arm positions (reach forward, hand to mouth,
//!   touch the other shoulder, rest in the lap). Arm positions only: nothing
//!   about the fingers or grip is measured or claimed.

use crate::armpose::JointPose;
use crate::clinical::Side;
use crate::math::Vec3;

/// How close (degrees) the hand direction must be to a direction target.
pub const TOLERANCE_DEG: f64 = 14.0;
/// How close (arm lengths) the wrist must be to a position target.
pub const POSITION_TOLERANCE: f64 = 0.14;
/// Default hold time (seconds) on a target.
pub const HOLD_SECONDS: f64 = 0.6;
/// Hold time of the isometric game.
pub const ISOMETRIC_HOLD_SECONDS: f64 = 5.0;
/// Time allowed per target while tracking is available.
pub const TARGET_SECONDS: f64 = 25.0;
pub const POINTS_PER_HIT: i64 = 10;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ReachKind {
    Tabletop,
    Supine,
    Isometric,
    AntiGravity,
    Functional,
}

impl ReachKind {
    pub fn hold_seconds(self) -> f64 {
        match self {
            ReachKind::Isometric => ISOMETRIC_HOLD_SECONDS,
            _ => HOLD_SECONDS,
        }
    }

    pub fn time_limit(self) -> f64 {
        match self {
            ReachKind::Isometric => TARGET_SECONDS + 3.0 * ISOMETRIC_HOLD_SECONDS,
            _ => TARGET_SECONDS,
        }
    }

    /// One line shown while playing.
    pub fn hint(self) -> &'static str {
        match self {
            ReachKind::Tabletop => {
                "Keep your arm on the table and slide your hand to the glowing target"
            }
            ReachKind::Supine => "Lift your arm to the glowing target and hold it there",
            ReachKind::Isometric => {
                "Hold your arm still on the target. This counts time held, not strength"
            }
            ReachKind::AntiGravity => "Lift your arm out to the side to the target and hold it",
            ReachKind::Functional => "Bring your hand to the glowing spot and hold it there",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Target {
    /// Unit direction from the shoulder, in the body frame.
    pub dir: Vec3,
    /// Wrist position (arm lengths) for functional tasks; `None` for a
    /// direction target.
    pub pos: Option<Vec3>,
    pub label: &'static str,
}

impl Target {
    fn direction(dir: Vec3) -> Self {
        Self {
            dir,
            pos: None,
            label: "",
        }
    }

    /// Where the target is drawn.
    pub fn anchor(&self, reach: f64) -> Vec3 {
        self.pos.unwrap_or_else(|| self.dir.scale(reach))
    }
}

/// The tracked hand: shoulder-to-wrist direction and the wrist position.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Hand {
    pub dir: Vec3,
    pub pos: Vec3,
}

impl Hand {
    pub fn from_wrist(pos: Vec3) -> Option<Hand> {
        Some(Hand {
            dir: pos.normalized()?,
            pos,
        })
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum ReachEvent {
    TargetHit { index: usize },
    TargetMissed { index: usize },
    RepDone { clean: bool },
    Finished,
}

#[derive(Clone, Debug)]
pub struct ReachRound {
    pub kind: ReachKind,
    pub reps: u32,
    /// Distance from the shoulder at which direction targets are drawn.
    pub reach: f64,
    pub targets: Vec<Target>,
    pub rep: u32,
    pub index: usize,
    pub hold: f64,
    /// Longest continuous hold reached on any target so far (seconds).
    pub best_hold: f64,
    pub waited: f64,
    pub hits: u32,
    pub misses: u32,
    pub clean_reps: u32,
    rep_hits: u32,
    pub points: i64,
}

fn angle_between_deg(a: Vec3, b: Vec3) -> f64 {
    let (Some(a), Some(b)) = (a.normalized(), b.normalized()) else {
        return 180.0;
    };
    a.dot(b).clamp(-1.0, 1.0).acos().to_degrees()
}

/// Highest elevation (degrees from hanging) the targets ask for, kept inside
/// what the patient measured so a target is never out of their range.
fn comfortable_elevation(rom_deg: Option<f64>, cap: f64) -> f64 {
    rom_deg.map_or(cap, |r| (r * 0.85).clamp(30.0, cap))
}

/// Direction `elevation` degrees from hanging, toward `azimuth` degrees from
/// forward (0) to the side (90) of the chosen arm.
fn direction(side: Side, elevation_deg: f64, azimuth_deg: f64) -> Vec3 {
    let (e, a) = (elevation_deg.to_radians(), azimuth_deg.to_radians());
    Vec3::new(side.sign() * e.sin() * a.sin(), e.sin() * a.cos(), -e.cos())
}

/// The four everyday positions, relative to the shoulder. The mouth and the
/// other shoulder lie toward the body's midline.
fn functional_targets(side: Side) -> Vec<Target> {
    let toward_body = -side.sign();
    let task = |label, x: f64, y: f64, z: f64| {
        let pos = Vec3::new(toward_body * x, y, z);
        Target {
            dir: pos.normalized().unwrap_or(Vec3::DOWN),
            pos: Some(pos),
            label,
        }
    };
    vec![
        task("Reach forward, as to a cup on a table", -0.0, 0.7, -0.3),
        task("Bring your hand to your mouth", 0.25, 0.3, 0.3),
        task("Reach across to your other shoulder", 0.45, 0.42, 0.05),
        task("Rest your hand in your lap", 0.1, 0.44, -0.6),
    ]
}

impl ReachRound {
    pub fn new(kind: ReachKind, side: Side, rom_deg: Option<f64>, reps: u32) -> Self {
        let targets = match kind {
            ReachKind::Tabletop => {
                // One constant elevation: the arm stays on the table.
                let e = comfortable_elevation(rom_deg, 75.0);
                // Forward-to-side azimuths, then back to the start.
                [20.0, 45.0, 70.0, 0.0]
                    .into_iter()
                    .map(|az| Target::direction(direction(side, e, az)))
                    .collect()
            }
            ReachKind::Supine => {
                let max = comfortable_elevation(rom_deg, 90.0);
                // Lift forward in steps, then lower back toward the side.
                [0.4 * max, 0.7 * max, max, 10.0_f64.min(0.3 * max)]
                    .into_iter()
                    .map(|deg| Target::direction(direction(side, deg, 0.0)))
                    .collect()
            }
            ReachKind::Isometric => {
                // One mid-range position, held still for several seconds.
                let e = 0.55 * comfortable_elevation(rom_deg, 90.0);
                vec![Target::direction(direction(side, e.max(25.0), 45.0))]
            }
            ReachKind::AntiGravity => {
                let max = comfortable_elevation(rom_deg, 100.0);
                // Out to the side in steps, then back down.
                [0.35 * max, 0.65 * max, max, 10.0_f64.min(0.3 * max)]
                    .into_iter()
                    .map(|deg| Target::direction(direction(side, deg, 90.0)))
                    .collect()
            }
            ReachKind::Functional => functional_targets(side),
        };
        Self {
            kind,
            reps: reps.max(1),
            reach: 0.9,
            targets,
            rep: 0,
            index: 0,
            hold: 0.0,
            best_hold: 0.0,
            waited: 0.0,
            hits: 0,
            misses: 0,
            clean_reps: 0,
            rep_hits: 0,
            points: 0,
        }
    }

    pub fn total_targets(&self) -> u32 {
        self.reps * self.targets.len() as u32
    }

    pub fn finished(&self) -> bool {
        self.rep >= self.reps
    }

    pub fn current(&self) -> Option<&Target> {
        (!self.finished()).then(|| &self.targets[self.index])
    }

    /// Fraction of targets reached: the score. Not a measure of strength.
    pub fn score_fraction(&self) -> f64 {
        f64::from(self.hits) / f64::from(self.total_targets())
    }

    /// Restart the hold, as after a sensor gap.
    pub fn interrupt(&mut self) {
        self.hold = 0.0;
    }

    fn on_target(&self, target: &Target, hand: &Hand) -> bool {
        match target.pos {
            Some(pos) => (hand.pos - pos).length() <= POSITION_TOLERANCE,
            None => angle_between_deg(hand.dir, target.dir) <= TOLERANCE_DEG,
        }
    }

    /// One step. `hand` is `None` when the arm is not tracked (nothing is
    /// scored and the target clock stands still).
    pub fn update(&mut self, hand: Option<Hand>, dt: f64) -> Vec<ReachEvent> {
        let mut events = Vec::new();
        let (Some(hand), Some(target)) = (hand, self.current().copied()) else {
            self.hold = 0.0;
            return events;
        };
        self.waited += dt;
        if self.on_target(&target, &hand) {
            self.hold += dt;
            self.best_hold = self.best_hold.max(self.hold);
        } else {
            self.hold = 0.0;
        }
        if self.hold >= self.kind.hold_seconds() {
            self.hits += 1;
            self.rep_hits += 1;
            self.points += POINTS_PER_HIT;
            events.push(ReachEvent::TargetHit { index: self.index });
            self.next_target(&mut events);
        } else if self.waited >= self.kind.time_limit() {
            self.misses += 1;
            events.push(ReachEvent::TargetMissed { index: self.index });
            self.next_target(&mut events);
        }
        events
    }

    fn next_target(&mut self, events: &mut Vec<ReachEvent>) {
        self.hold = 0.0;
        self.waited = 0.0;
        self.index += 1;
        if self.index >= self.targets.len() {
            self.index = 0;
            self.rep += 1;
            let clean = self.rep_hits as usize == self.targets.len();
            if clean {
                self.clean_reps += 1;
            }
            self.rep_hits = 0;
            events.push(ReachEvent::RepDone { clean });
            if self.finished() {
                events.push(ReachEvent::Finished);
            }
        }
    }
}

/// The simulator's arm pose for a target: a direction target needs only the
/// shoulder; a position target is found by searching the joint angles for the
/// wrist position closest to it. Practice only, never used with real sensors.
pub fn solve_pose(side: Side, target: &Target) -> JointPose {
    use crate::armpose::elevation_and_plane;
    let Some(want) = target.pos else {
        let (elevation, plane) = elevation_and_plane(target.dir, side);
        return JointPose {
            plane_deg: plane,
            elevation_deg: elevation,
            ..JointPose::REST
        };
    };
    let mut best = (f64::MAX, JointPose::REST);
    // Plane 90 is straight ahead and 180 is across the body.
    for elevation in (0..=150).step_by(5) {
        for plane in (-30..=180).step_by(5) {
            for elbow in (0..=150).step_by(10) {
                let pose = JointPose {
                    plane_deg: f64::from(plane),
                    elevation_deg: f64::from(elevation),
                    elbow_deg: f64::from(elbow),
                    ..JointPose::REST
                };
                let wrist = pose.state(side).skeleton(side).wrist;
                let miss = (wrist - want).length();
                if miss < best.0 {
                    best = (miss, pose);
                }
            }
        }
    }
    best.1
}

/// Like [`solve_pose`] for a position target, but searches only near the
/// previous solution (cheap, for a goal that moves a little each step) and
/// falls back to the full search when that misses the target.
pub fn solve_pose_near(side: Side, target: &Target, previous: Option<JointPose>) -> JointPose {
    let (Some(want), Some(prev)) = (target.pos, previous) else {
        return solve_pose(side, target);
    };
    let mut best = (f64::MAX, prev);
    for de in (-20..=20).step_by(4) {
        for dp in (-20..=20).step_by(4) {
            for dl in (-20..=20).step_by(4) {
                let pose = JointPose {
                    plane_deg: (prev.plane_deg + f64::from(dp)).clamp(-30.0, 180.0),
                    elevation_deg: (prev.elevation_deg + f64::from(de)).clamp(0.0, 150.0),
                    elbow_deg: (prev.elbow_deg + f64::from(dl)).clamp(0.0, 150.0),
                    ..JointPose::REST
                };
                let miss = (pose.state(side).skeleton(side).wrist - want).length();
                if miss < best.0 {
                    best = (miss, pose);
                }
            }
        }
    }
    if best.0 <= 0.05 {
        best.1
    } else {
        solve_pose(side, target)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn toward(dir: Vec3) -> Option<Hand> {
        Hand::from_wrist(dir.scale(0.9))
    }

    fn at(target: &Target) -> Option<Hand> {
        match target.pos {
            Some(pos) => Hand::from_wrist(pos),
            None => toward(target.dir),
        }
    }

    fn hold_on(round: &mut ReachRound, hand: Option<Hand>, seconds: f64) -> Vec<ReachEvent> {
        let mut out = Vec::new();
        let mut t = 0.0;
        while t < seconds {
            out.extend(round.update(hand, 0.05));
            t += 0.05;
        }
        out
    }

    const KINDS: [ReachKind; 5] = [
        ReachKind::Tabletop,
        ReachKind::Supine,
        ReachKind::Isometric,
        ReachKind::AntiGravity,
        ReachKind::Functional,
    ];

    #[test]
    fn holding_the_hand_on_each_target_scores_every_target() {
        for kind in KINDS {
            let mut round = ReachRound::new(kind, Side::Right, Some(120.0), 2);
            let mut events = Vec::new();
            while !round.finished() {
                let hand = at(round.current().unwrap());
                events.extend(hold_on(&mut round, hand, kind.hold_seconds() + 0.2));
            }
            assert_eq!(round.hits, round.total_targets(), "{kind:?}");
            assert_eq!((round.misses, round.clean_reps), (0, 2));
            assert!((round.score_fraction() - 1.0).abs() < 1e-9);
            assert_eq!(events.last(), Some(&ReachEvent::Finished));
        }
    }

    #[test]
    fn passing_through_a_target_without_holding_does_not_count() {
        let mut round = ReachRound::new(ReachKind::Supine, Side::Right, None, 1);
        let on = at(round.current().unwrap());
        hold_on(&mut round, on, HOLD_SECONDS * 0.5);
        hold_on(&mut round, toward(Vec3::DOWN), 1.0);
        hold_on(&mut round, on, HOLD_SECONDS * 0.5);
        assert_eq!(round.hits, 0, "the hold restarts when the hand leaves");
    }

    #[test]
    fn the_isometric_hold_must_be_unbroken_and_counts_time_only() {
        let mut round = ReachRound::new(ReachKind::Isometric, Side::Left, Some(100.0), 1);
        let on = at(round.current().unwrap());
        // Almost there, then a slip: the hold starts again.
        hold_on(&mut round, on, ISOMETRIC_HOLD_SECONDS - 0.5);
        assert!(round.best_hold > ISOMETRIC_HOLD_SECONDS - 0.7 && round.hits == 0);
        hold_on(&mut round, toward(Vec3::DOWN), 0.2);
        assert_eq!(round.hold, 0.0);
        hold_on(&mut round, on, ISOMETRIC_HOLD_SECONDS + 0.2);
        assert_eq!((round.hits, round.targets.len()), (1, 1));
    }

    #[test]
    fn a_target_is_missed_after_the_time_limit_and_the_round_goes_on() {
        let mut round = ReachRound::new(ReachKind::Tabletop, Side::Left, None, 1);
        let events = hold_on(&mut round, toward(Vec3::DOWN), TARGET_SECONDS + 1.0);
        assert!(
            events
                .iter()
                .any(|e| matches!(e, ReachEvent::TargetMissed { index: 0 }))
        );
        assert_eq!((round.misses, round.index), (1, 1));
    }

    #[test]
    fn a_sensor_gap_stops_the_clock_and_scores_nothing() {
        for kind in KINDS {
            let mut round = ReachRound::new(kind, Side::Right, None, 1);
            for _ in 0..2000 {
                assert!(round.update(None, 0.05).is_empty());
            }
            assert_eq!((round.hits, round.misses, round.index), (0, 0, 0));
            assert_eq!(round.waited, 0.0);
        }
    }

    #[test]
    fn tabletop_targets_share_one_height_and_follow_the_chosen_side() {
        for side in [Side::Left, Side::Right] {
            let round = ReachRound::new(ReachKind::Tabletop, side, Some(100.0), 1);
            let z0 = round.targets[0].dir.z;
            assert!(round.targets.iter().all(|t| (t.dir.z - z0).abs() < 1e-9));
            assert!(round.targets[2].dir.x * side.sign() > 0.0);
        }
    }

    #[test]
    fn supine_and_antigravity_targets_stay_inside_the_patients_range() {
        for kind in [ReachKind::Supine, ReachKind::AntiGravity] {
            let round = ReachRound::new(kind, Side::Right, Some(60.0), 1);
            let top = round
                .targets
                .iter()
                .map(|t| angle_between_deg(t.dir, Vec3::DOWN))
                .fold(0.0, f64::max);
            assert!(
                top <= 60.0 * 0.85 + 1e-6 || top <= 30.0 + 1e-6,
                "{kind:?} {top}"
            );
        }
        let supine = ReachRound::new(ReachKind::Supine, Side::Right, None, 1);
        assert!(
            supine
                .targets
                .iter()
                .all(|t| t.dir.y >= 0.0 && t.dir.x == 0.0)
        );
        let side = ReachRound::new(ReachKind::AntiGravity, Side::Left, None, 1);
        assert!(
            side.targets
                .iter()
                .all(|t| t.dir.y.abs() < 1e-9 && t.dir.x <= 0.0)
        );
    }

    #[test]
    fn functional_targets_are_arm_positions_with_a_name_and_no_hand_claims() {
        for side in [Side::Left, Side::Right] {
            let round = ReachRound::new(ReachKind::Functional, side, None, 1);
            assert_eq!(round.targets.len(), 4);
            for t in &round.targets {
                assert!(t.pos.is_some() && !t.label.is_empty());
                let l = t.label.to_lowercase();
                assert!(!l.contains("grip") && !l.contains("finger") && !l.contains("grasp"));
            }
            // Mouth and other shoulder are toward the body's midline.
            assert!(round.targets[1].pos.unwrap().x * side.sign() < 0.0);
        }
    }

    #[test]
    fn a_position_target_needs_the_wrist_there_not_just_the_direction() {
        let mut round = ReachRound::new(ReachKind::Functional, Side::Right, None, 1);
        let target = *round.current().unwrap();
        // Same direction, wrong distance.
        let far = Hand::from_wrist(target.dir.scale(1.0)).unwrap();
        hold_on(&mut round, Some(far), 2.0);
        assert_eq!(round.hits, 0);
        hold_on(&mut round, at(&target), HOLD_SECONDS + 0.2);
        assert_eq!(round.hits, 1);
    }

    #[test]
    fn the_simulator_can_reach_every_target_it_is_asked_for() {
        for kind in KINDS {
            for side in [Side::Left, Side::Right] {
                let round = ReachRound::new(kind, side, Some(120.0), 1);
                for t in &round.targets {
                    let pose = solve_pose(side, t);
                    let wrist = pose.state(side).skeleton(side).wrist;
                    let hand = Hand::from_wrist(wrist).unwrap();
                    assert!(
                        round.on_target(t, &hand),
                        "{kind:?} {side:?} {} {wrist:?}",
                        t.label
                    );
                }
            }
        }
    }

    #[test]
    fn an_unreadable_direction_never_hits() {
        assert_eq!(angle_between_deg(Vec3::ZERO, Vec3::X), 180.0);
        assert!(Hand::from_wrist(Vec3::ZERO).is_none());
    }
}
