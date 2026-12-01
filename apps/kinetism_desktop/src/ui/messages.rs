//! Patient messages: the conversation with the assigned physiotherapist and
//! the reminders and decisions the app sends. Messages go only to the
//! physiotherapist assigned to the patient; the database enforces that.

use crate::app::{KinetismApp, Screen};
use crate::model::new_id;
use crate::supabase::physio::{Action, Message};
use crate::theme;
use crate::ui;
use eframe::egui::{self, RichText};

#[derive(Default)]
pub struct InboxState {
    pub draft: String,
    /// The invitation code being typed by a patient without a linked record.
    pub claim_code: String,
    /// Reading was already reported once since the screen opened, so a refused
    /// update is not retried every frame.
    pub marked: bool,
    /// The messages were already reported as read once since opening.
    pub messages_marked: bool,
}

/// Ids of the messages `me` has received and not read.
pub fn unread_ids(messages: &[&Message], me: &str) -> Vec<String> {
    messages
        .iter()
        .filter(|m| m.recipient_id == me && !m.read)
        .map(|m| m.id.clone())
        .collect()
}

/// Notice kinds a patient reads in the list; a message notice is the message.
fn shown_notice(kind: &str) -> bool {
    kind != "message"
}

impl KinetismApp {
    fn my_user_id(&self) -> Option<String> {
        self.auth.identity().map(|i| i.user.id.clone())
    }

    /// Unread messages for the signed-in patient.
    pub(crate) fn unread_message_count(&self) -> usize {
        let (Some(me), Some(patient)) = (self.my_user_id(), self.current_patient()) else {
            return 0;
        };
        unread_ids(&self.store.messages_for(&patient.id), &me).len()
    }

    pub(crate) fn messages_screen(&mut self, ui: &mut egui::Ui) {
        let (Some(patient), Some(me)) = (self.current_patient(), self.my_user_id()) else {
            self.screen = Screen::Welcome;
            return;
        };
        let (thread, unread) = {
            let all = self.store.messages_for(&patient.id);
            let mut thread: Vec<(bool, String, String)> = all
                .iter()
                .map(|m| {
                    let when = m
                        .created_at
                        .map(|t| {
                            t.with_timezone(&chrono::Local)
                                .format("%d %b %H:%M")
                                .to_string()
                        })
                        .unwrap_or_default();
                    (m.sender_id == me, when, m.body.clone())
                })
                .collect();
            // Newest first from the store: show the oldest at the top.
            thread.reverse();
            (thread, unread_ids(&all, &me))
        };
        let unread_notices: Vec<String> = self
            .store
            .notices
            .iter()
            .filter(|n| !n.read)
            .map(|n| n.id.clone())
            .collect();
        // Opening the screen reads everything on it (one update at a time).
        if !self.inbox.marked && !self.store.action_busy {
            if !unread.is_empty() && !self.inbox.messages_marked {
                self.store.act(Action::MarkMessagesRead(unread));
                self.inbox.messages_marked = true;
            } else if !unread_notices.is_empty() {
                self.store.act(Action::MarkNoticesRead(unread_notices));
                self.inbox.marked = true;
            } else {
                self.inbox.marked = true;
            }
        }

        ui::eyebrow(ui, "Your care team");
        ui::title(ui, "Messages");
        let notices: Vec<(String, bool)> = self
            .store
            .notices
            .iter()
            .filter(|n| shown_notice(&n.kind) && !n.body.is_empty())
            .filter(|n| n.patient_id.as_deref().is_none_or(|p| p == patient.id))
            .take(5)
            .map(|n| (n.body.clone(), n.read))
            .collect();
        if !notices.is_empty() {
            ui::card(ui, |ui| {
                ui::eyebrow(ui, "Updates");
                for (body, read) in &notices {
                    ui.label(if *read {
                        ui::muted(format!("• {body}"))
                    } else {
                        RichText::new(format!("• {body}")).strong()
                    });
                }
            });
            ui.add_space(6.0);
        }
        egui::ScrollArea::vertical()
            .max_height((ui.available_height() - 150.0).max(120.0))
            .stick_to_bottom(true)
            .show(ui, |ui| {
                if thread.is_empty() {
                    ui.label(ui::muted("No messages yet."));
                }
                for (mine, when, body) in &thread {
                    ui::card(ui, |ui| {
                        ui.horizontal(|ui| {
                            ui.label(
                                RichText::new(if *mine { "You" } else { "Your physiotherapist" })
                                    .strong()
                                    .color(if *mine { theme::ACCENT } else { theme::TEXT }),
                            );
                            ui.label(ui::small(when.as_str()));
                        });
                        ui.label(body.as_str());
                    });
                    ui.add_space(4.0);
                }
            });
        ui.add_space(6.0);
        let recipient = self.store.patient_physios.get(&patient.id).cloned();
        match recipient {
            None => {
                ui.label(ui::muted(
                    "No physiotherapist is assigned to you yet, so you cannot send a message.",
                ));
            }
            Some(recipient) => {
                ui.add(
                    egui::TextEdit::multiline(&mut self.inbox.draft)
                        .hint_text(
                            "Write to your physiotherapist. For anything urgent, call your clinic.",
                        )
                        .desired_width(f32::INFINITY)
                        .desired_rows(2),
                );
                let long = self.inbox.draft.chars().count() > 4000;
                if long {
                    ui.label(ui::small("A message can be at most 4000 characters."));
                }
                let ready = !self.inbox.draft.trim().is_empty() && !long && !self.store.action_busy;
                if ui::primary_enabled(ui, ready, "Send").clicked() {
                    self.store.act(Action::SendMessage {
                        client_id: new_id("msg"),
                        patient_id: patient.id.clone(),
                        recipient_id: recipient,
                        body: self.inbox.draft.clone(),
                    });
                    self.inbox.draft.clear();
                }
            }
        }
        if let Some(Err(e)) = &self.store.action_result {
            ui.label(RichText::new(e.as_str()).color(theme::ERROR));
        }
        ui.add_space(6.0);
        if ui::secondary(ui, "Back").clicked() {
            self.screen = Screen::Welcome;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn message(id: &str, from: &str, to: &str, read: bool) -> Message {
        Message {
            id: id.into(),
            patient_id: "p1".into(),
            sender_id: from.into(),
            recipient_id: to.into(),
            body: "hi".into(),
            created_at: None,
            read,
        }
    }

    #[test]
    fn only_unread_messages_sent_to_me_count_as_new() {
        let all = [
            message("a", "physio", "me", false),
            message("b", "physio", "me", true),
            message("c", "me", "physio", false),
        ];
        let refs: Vec<&Message> = all.iter().collect();
        assert_eq!(unread_ids(&refs, "me"), ["a"]);
        assert!(unread_ids(&refs, "someone-else").is_empty());
    }

    #[test]
    fn a_message_notice_is_not_listed_twice() {
        assert!(!shown_notice("message"));
        for kind in [
            "plan_pending",
            "approval_decision",
            "plan_change",
            "reminder",
        ] {
            assert!(shown_notice(kind));
        }
    }
}
