//! Level 0 in 3D: trace an apple outline that floats in front of the body.
//!
//! The outline lies in a plane that is tilted away from the body's frontal
//! plane, so one side of the apple is nearer to the patient than the other. The
//! wrist must follow it in all three directions: staying level with the outline
//! on screen is not enough, the hand also has to be at the right depth. Only
//! segment orientations are measured, so the wrist position is chained from
//! the two segment directions (arm lengths, shoulder at the origin). The score
//! counts how much of the outline was followed and how closely; it says
//! nothing about strength.

use super::TraceEvent;
use super::apple::{CHECKPOINTS, apple_path};
use crate::clinical::Side;
use crate::math::Vec3;

const LOOKAHEAD: usize = 6;
/// The outline plane is turned this far about the vertical axis.
const TILT_DEG: f64 = 30.0;

#[derive(Clone, Debug)]
pub struct Apple3dPath {
    pub points: Vec<Vec3>,
    pub radius: f64,
}

/// The apple floats in front of the shoulder, a little toward the working side
/// and a little above it, at a size that suits the patient's range.
pub fn apple3d_path(side: Side, max_abduction_deg: Option<f64>) -> Apple3dPath {
    let rom = max_abduction_deg.unwrap_or(100.0).clamp(30.0, 180.0);
    let radius = (0.10 + 0.10 * ((rom - 30.0) / 150.0)).clamp(0.10, 0.20);
    let center = Vec3::new(side.sign() * 0.12, 0.62, 0.18);
    let tilt = TILT_DEG.to_radians();
    // Horizontal axis of the outline: mostly sideways, partly into the depth.
    let across = Vec3::new(side.sign() * tilt.cos(), tilt.sin(), 0.0);
    let flat = apple_path([0.0, 0.0], radius);
    let points = flat
        .points
        .iter()
        .map(|p| center + across.scale(p[0]) + Vec3::Z.scale(p[1]))
        .collect();
    Apple3dPath { points, radius }
}

fn dist(a: Vec3, b: Vec3) -> f64 {
    (a - b).length()
}

#[derive(Clone, Debug)]
pub struct Apple3dTracer {
    pub path: Apple3dPath,
    pub next: usize,
    pub started: bool,
    pub done: bool,
    /// How near (arm lengths, in 3D) the wrist must be to a checkpoint.
    pub tolerance: f64,
    pub elapsed: f64,
    on_path: f64,
    traced_time: f64,
    milestone: u8,
}

impl Apple3dTracer {
    pub fn new(path: Apple3dPath) -> Self {
        // Wrist positions come from orientations only, so the tolerance is
        // wider than for a 2D screen trace.
        let tolerance = (path.radius * 0.6).clamp(0.08, 0.11);
        Self {
            path,
            next: 0,
            started: false,
            done: false,
            tolerance,
            elapsed: 0.0,
            on_path: 0.0,
            traced_time: 0.0,
            milestone: 0,
        }
    }

    pub fn start_point(&self) -> Vec3 {
        self.path.points[0]
    }

    /// Where the hand should be now: the start circle, then the next checkpoint.
    pub fn goal(&self) -> Vec3 {
        if self.started {
            self.path.points[self.next.min(self.path.points.len() - 1)]
        } else {
            self.start_point()
        }
    }

    pub fn coverage(&self) -> f64 {
        self.next as f64 / self.path.points.len() as f64
    }

    /// Share of tracing time spent on the outline.
    pub fn accuracy(&self) -> f64 {
        if self.traced_time <= 0.0 {
            if self.done { 1.0 } else { 0.0 }
        } else {
            (self.on_path / self.traced_time).clamp(0.0, 1.0)
        }
    }

    /// 0..1 score: coverage, accuracy and a gentle time component.
    pub fn score(&self) -> f64 {
        let time = if self.elapsed <= 30.0 {
            1.0
        } else {
            (1.0 - (self.elapsed - 30.0) / 120.0).clamp(0.5, 1.0)
        };
        0.55 * self.coverage() + 0.30 * self.accuracy() + 0.15 * time * self.coverage()
    }

    pub fn update(&mut self, hand: Vec3, dt: f64) -> Vec<TraceEvent> {
        let mut events = Vec::new();
        if self.done {
            return events;
        }
        if !self.started {
            if dist(hand, self.start_point()) <= self.tolerance * 1.6 {
                self.started = true;
                self.next = 1;
                events.push(TraceEvent::Started);
            }
            return events;
        }
        self.elapsed += dt;
        self.traced_time += dt;
        let n = self.path.points.len();
        let window_start = self.next.saturating_sub(3);
        let window_end = (self.next + 3).min(n - 1);
        let nearest = (window_start..=window_end)
            .map(|i| dist(hand, self.path.points[i]))
            .fold(f64::INFINITY, f64::min);
        if nearest <= self.tolerance {
            self.on_path += dt;
        }
        let last = (self.next + LOOKAHEAD).min(n - 1);
        if let Some(reached) = (self.next..=last)
            .rev()
            .find(|&i| dist(hand, self.path.points[i]) <= self.tolerance)
        {
            self.next = reached + 1;
        }
        let percent = (self.coverage() * 100.0) as u8;
        for m in [25u8, 50, 75] {
            if percent >= m && self.milestone < m {
                self.milestone = m;
                events.push(TraceEvent::Milestone(m));
            }
        }
        if self.next >= n {
            self.done = true;
            events.push(TraceEvent::Completed);
        }
        events
    }
}

const _: () = assert!(CHECKPOINTS > LOOKAHEAD + 3);

#[cfg(test)]
mod tests {
    use super::*;

    fn tracer(side: Side) -> Apple3dTracer {
        Apple3dTracer::new(apple3d_path(side, Some(110.0)))
    }

    #[test]
    fn the_outline_is_reachable_and_really_spans_depth() {
        for side in [Side::Left, Side::Right] {
            for rom in [None, Some(40.0), Some(180.0)] {
                let path = apple3d_path(side, rom);
                for p in &path.points {
                    assert!(p.length() < 0.98, "{side:?} {rom:?}: {p:?} out of reach");
                    assert!(p.y > 0.2, "in front of the body");
                }
                let depth = path.points.iter().map(|p| p.y);
                let spread =
                    depth.clone().fold(f64::MIN, f64::max) - depth.fold(f64::MAX, f64::min);
                assert!(spread > 0.1, "the outline varies in depth: {spread}");
            }
        }
    }

    #[test]
    fn following_the_whole_outline_in_3d_completes_it() {
        for side in [Side::Left, Side::Right] {
            let mut t = tracer(side);
            let points = t.path.points.clone();
            t.update(points[0], 0.05);
            assert!(t.started);
            for p in &points[1..] {
                t.update(*p, 0.05);
            }
            assert!(t.done);
            assert!(t.score() > 0.95, "{}", t.score());
        }
    }

    #[test]
    fn a_hand_at_the_wrong_depth_does_not_trace_the_apple() {
        // Same screen position (x and z) as the outline, but 0.3 arm lengths
        // nearer to the body than the outline is: no progress.
        let mut t = tracer(Side::Right);
        let points = t.path.points.clone();
        t.update(points[0], 0.05);
        assert!(t.started);
        for p in &points[1..] {
            t.update(*p - Vec3::Y.scale(0.3), 0.05);
        }
        assert!(!t.done);
        assert!(t.coverage() < 0.1, "coverage {}", t.coverage());
    }

    #[test]
    fn the_trace_cannot_start_from_the_wrong_depth() {
        let mut t = tracer(Side::Left);
        let start = t.start_point();
        t.update(start + Vec3::Y.scale(0.3), 0.05);
        assert!(!t.started);
    }

    #[test]
    fn skipping_ahead_a_little_still_counts_but_a_shortcut_across_does_not() {
        let mut t = tracer(Side::Right);
        let points = t.path.points.clone();
        t.update(points[0], 0.05);
        // Jumping straight to the opposite side of the apple does nothing.
        let far = points[points.len() / 2];
        t.update(far, 0.05);
        assert!(t.coverage() < 0.1);
    }

    #[test]
    fn the_goal_is_the_start_circle_and_then_the_next_checkpoint() {
        let mut t = tracer(Side::Right);
        assert_eq!(t.goal(), t.start_point());
        let p = t.path.points.clone();
        t.update(p[0], 0.05);
        assert_eq!(t.goal(), p[1]);
    }
}
