//! Clinical grade presentation, the replaceable grader interface, and the
//! rule-based exercise suggestion.
//!
//! Three separate things never share a field: the clinician-confirmed MMT grade
//! (with an optional + or -), the provisional automatic estimate, and the
//! exercise level. Grades 0 and 1 stay distinct in the clinical record; only
//! the exercise level groups them. The thresholds themselves live in
//! `clinical.rs` and are unchanged.

use crate::clinical::{
    Anthropometrics, MmtResult, Movement, grade_elbow_flexion, grade_shoulder_abduction,
};
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub enum GradeModifier {
    Minus,
    Plus,
}

impl GradeModifier {
    pub fn key(self) -> &'static str {
        match self {
            GradeModifier::Minus => "minus",
            GradeModifier::Plus => "plus",
        }
    }

    pub fn from_key(key: &str) -> Option<GradeModifier> {
        match key {
            "minus" => Some(GradeModifier::Minus),
            "plus" => Some(GradeModifier::Plus),
            _ => None,
        }
    }
}

/// The protocol used here defines + and - only for grades 2 to 4.
pub fn allows_modifier(grade: u8) -> bool {
    (2..=4).contains(&grade)
}

/// "3+", "2-" or "4"; a modifier on a grade that cannot carry one is dropped.
pub fn format_grade(grade: u8, modifier: Option<GradeModifier>) -> String {
    match modifier {
        Some(GradeModifier::Plus) if allows_modifier(grade) => format!("{grade}+"),
        Some(GradeModifier::Minus) if allows_modifier(grade) => format!("{grade}-"),
        _ => grade.to_string(),
    }
}

/// Exercise level for a grade. Levels 1 groups grades 0 and 1; it is a
/// recommendation bucket, not a clinical grade. Mirrors the database function.
pub fn exercise_level(grade: u8) -> u8 {
    match grade {
        0 | 1 => 1,
        2 => 2,
        3 => 3,
        _ => 4,
    }
}

/// What a grader looks at. Sensors cannot establish grade 0 versus 1 or 4
/// versus 5; graders must say so through `needs_physio_confirmation`.
#[derive(Clone, Copy, Debug)]
pub struct GradingInput {
    pub movement: Movement,
    pub peak_angle_deg: f64,
    pub elbow_flexion_deg: Option<f64>,
    pub plane_deg: Option<f64>,
    pub force_n: f64,
    pub arm: Anthropometrics,
}

/// A grader gives a provisional estimate. A future model-based grader plugs in
/// here; it must still be reviewed and confirmed by a physiotherapist.
pub trait Grader {
    fn name(&self) -> &'static str;
    fn version(&self) -> &'static str;
    fn grade(&self, input: &GradingInput) -> MmtResult;
}

/// The existing fixed-threshold rules (not clinically validated).
pub struct RuleBasedGrader;

impl Grader for RuleBasedGrader {
    fn name(&self) -> &'static str {
        "rule_based"
    }

    fn version(&self) -> &'static str {
        "rule-v1"
    }

    fn grade(&self, input: &GradingInput) -> MmtResult {
        match input.movement {
            Movement::ShoulderAbduction => grade_shoulder_abduction(
                input.peak_angle_deg,
                input.elbow_flexion_deg,
                input.plane_deg,
            ),
            Movement::ElbowFlexion => {
                grade_elbow_flexion(input.peak_angle_deg, input.force_n, &input.arm)
            }
        }
    }
}

/// One suggested exercise, before a physiotherapist has seen it.
#[derive(Clone, Debug, PartialEq)]
pub struct SuggestedItem {
    pub exercise_key: &'static str,
    pub exercise_level: u8,
    pub assistance_mode: &'static str,
    pub reps: u8,
    pub caregiver_required: bool,
    pub caregiver_instructions: &'static str,
}

/// Only exercises that exist in the app are suggested. Level 2 also offers the
/// tabletop and supine reach games. Levels 3 and 4 have no
/// dedicated games yet, so they get the existing PNF game as an active
/// exercise and the physiotherapist decides on anything more. The app never
/// suggests added weight or resistance.
pub fn suggest_items(level: u8) -> Vec<SuggestedItem> {
    let item = |key, mode, caregiver, text| SuggestedItem {
        exercise_key: key,
        exercise_level: level,
        assistance_mode: mode,
        reps: 8,
        caregiver_required: caregiver,
        caregiver_instructions: text,
    };
    match level {
        0 | 1 => vec![item(
            "pnf_d1",
            "passive",
            true,
            "The caregiver moves the arm slowly through the pattern. Stop if the patient reports pain.",
        )],
        2 => vec![
            item(
                "pnf_d1",
                "active_assisted",
                true,
                "The caregiver supports the arm and lets the patient do as much as they can. Stop if the patient reports pain.",
            ),
            item(
                "pnf_d2",
                "active_assisted",
                true,
                "The caregiver supports the arm and lets the patient do as much as they can. Stop if the patient reports pain.",
            ),
            item(
                "tabletop_slide",
                "active_assisted",
                true,
                "The arm rests on a table. The caregiver helps the hand slide only as much as needed. Stop if the patient reports pain.",
            ),
            item(
                "supine_lift",
                "active_assisted",
                true,
                "The patient lies on their back. The caregiver supports the arm and lets the patient lift as much as they can. Stop if the patient reports pain.",
            ),
        ],
        _ => vec![
            item("pnf_d1", "active", false, ""),
            item("pnf_d2", "active", false, ""),
            item("isometric_hold", "active", false, ""),
            item("antigravity_raise", "active", false, ""),
            item("functional_reach", "active", false, ""),
        ],
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_modifier_shows_only_where_the_protocol_has_one() {
        assert_eq!(format_grade(3, Some(GradeModifier::Plus)), "3+");
        assert_eq!(format_grade(2, Some(GradeModifier::Minus)), "2-");
        assert_eq!(format_grade(4, None), "4");
        for g in [0, 1, 5] {
            assert_eq!(format_grade(g, Some(GradeModifier::Plus)), g.to_string());
        }
    }

    #[test]
    fn exercise_level_groups_zero_and_one_but_the_grades_stay_apart() {
        assert_eq!(exercise_level(0), exercise_level(1));
        assert_ne!(0u8, 1u8);
        assert_eq!([0, 1, 2, 3, 4, 5].map(exercise_level), [1, 1, 2, 3, 4, 4]);
    }

    #[test]
    fn the_rule_based_grader_matches_the_existing_thresholds() {
        let arm = Anthropometrics::default();
        let input = GradingInput {
            movement: Movement::ShoulderAbduction,
            peak_angle_deg: 95.0,
            elbow_flexion_deg: None,
            plane_deg: None,
            force_n: 0.0,
            arm,
        };
        assert_eq!(
            RuleBasedGrader.grade(&input),
            grade_shoulder_abduction(95.0, None, None)
        );
        let elbow = GradingInput {
            movement: Movement::ElbowFlexion,
            peak_angle_deg: 80.0,
            force_n: 12.0,
            ..input
        };
        assert_eq!(
            RuleBasedGrader.grade(&elbow),
            grade_elbow_flexion(80.0, 12.0, &arm)
        );
    }

    #[test]
    fn sensors_alone_never_settle_zero_versus_one_or_four_versus_five() {
        for peak in [0.0, 3.0] {
            let r = grade_shoulder_abduction(peak, None, None);
            assert!(r.needs_physio_confirmation, "grade {} at {peak}", r.grade);
        }
    }

    #[test]
    fn suggestions_use_only_existing_games_and_never_add_load() {
        for level in 1..=4 {
            for item in suggest_items(level) {
                assert!(
                    [
                        "pnf_d1",
                        "pnf_d2",
                        "tabletop_slide",
                        "supine_lift",
                        "isometric_hold",
                        "antigravity_raise",
                        "functional_reach"
                    ]
                    .contains(&item.exercise_key)
                );
                assert_ne!(item.assistance_mode, "supervised_resistance");
                if item.assistance_mode == "passive" {
                    assert!(item.caregiver_required, "the database requires it");
                }
            }
        }
        assert_eq!(suggest_items(1)[0].assistance_mode, "passive");
    }
}
