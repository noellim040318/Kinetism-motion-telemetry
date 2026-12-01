//! Sign-in screen. One form for everyone: the role comes from the account.

use crate::app::KinetismApp;
use crate::auth::Phase;
use crate::theme;
use crate::ui;
use eframe::egui::{self, RichText, TextEdit};

impl KinetismApp {
    pub(crate) fn login_screen(&mut self, ui: &mut egui::Ui) {
        ui.vertical_centered(|ui| {
            ui.add_space(60.0);
            ui::eyebrow(ui, "Kinetism");
            ui::title(ui, if self.auth.signing_up { "Create patient account" } else { "Sign in" });
            ui.add_space(12.0);
            ui.set_max_width(420.0);
            ui::card(ui, |ui| {
                if let Phase::Unavailable(why) = &self.auth.phase {
                    ui.label(RichText::new(why.as_str()).color(theme::ERROR));
                    ui.label(ui::muted(
                        "Fix the Supabase settings (see supabase/README.md) and restart.",
                    ));
                    return;
                }
                let busy = matches!(self.auth.phase, Phase::Busy);
                ui.label(ui::muted("Email"));
                let email = ui.add_enabled(
                    !busy,
                    TextEdit::singleline(&mut self.auth.email)
                        .hint_text("you@example.com")
                        .desired_width(f32::INFINITY),
                );
                ui.add_space(6.0);
                ui.label(ui::muted("Password"));
                let password = ui.add_enabled(
                    !busy,
                    TextEdit::singleline(&mut self.auth.password)
                        .password(true)
                        .desired_width(f32::INFINITY),
                );
                let signing_up = self.auth.signing_up;
                let mut again_field = None;
                if signing_up {
                    ui.add_space(6.0);
                    ui.label(ui::muted("Repeat the password"));
                    again_field = Some(ui.add_enabled(
                        !busy,
                        TextEdit::singleline(&mut self.auth.password_again)
                            .password(true)
                            .desired_width(f32::INFINITY),
                    ));
                    ui.label(ui::small(
                        "At least 10 characters. This creates a patient account. Your physiotherapist then gives you an invitation code to link it to your record.",
                    ));
                }
                let enter = (email.lost_focus()
                    || password.lost_focus()
                    || again_field.as_ref().is_some_and(|f| f.lost_focus()))
                    && ui.input(|i| i.key_pressed(egui::Key::Enter));
                if let Some(notice) = &self.auth.notice {
                    ui.add_space(6.0);
                    ui.label(RichText::new(notice.as_str()).color(theme::GOOD));
                }
                if let Some(error) = &self.auth.error {
                    ui.add_space(6.0);
                    ui.label(RichText::new(error.as_str()).color(theme::ERROR));
                }
                ui.add_space(10.0);
                let label = match (busy, signing_up) {
                    (true, true) => "Creating account…",
                    (true, false) => "Signing in…",
                    (false, true) => "Create account",
                    (false, false) => "Sign in",
                };
                if (ui::primary_enabled(ui, !busy, label).clicked() || enter) && !busy {
                    let handle = self.runtime_handle();
                    let ctx = ui.ctx().clone();
                    if signing_up {
                        self.auth.submit_sign_up(&handle, &ctx);
                    } else {
                        self.auth.submit(&handle, &ctx);
                    }
                }
                ui.add_space(6.0);
                let switch = if signing_up {
                    "I already have an account: sign in"
                } else {
                    "New patient? Create an account"
                };
                if !busy && ui.link(switch).clicked() {
                    self.auth.signing_up = !self.auth.signing_up;
                    self.auth.error = None;
                    self.auth.notice = None;
                    self.auth.password.clear();
                    self.auth.password_again.clear();
                }
            });
            ui.add_space(8.0);
            ui.label(ui::small(
                "Physiotherapist accounts are set up by your clinic's administrator. A new account here is always a patient account.",
            ));
        });
    }
}
