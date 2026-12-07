use clap::ValueEnum;
use serde::Serialize;
use std::{
    env,
    io::{self, IsTerminal, Write},
};
use unicode_width::UnicodeWidthStr;

#[derive(Clone, Copy, Default, ValueEnum)]
pub enum Color {
    #[default]
    Auto,
    Always,
    Never,
}

#[derive(Clone, Copy)]
pub enum Tone {
    Cyan,
    Dim,
    Green,
    Amber,
    Red,
    Plain,
}

pub const fn indicator(tone: Tone) -> char {
    match tone {
        Tone::Green => '●',
        Tone::Amber => '◐',
        Tone::Red => '✕',
        _ => '○',
    }
}

pub struct Output {
    pub json: bool,
    pub color: bool,
    pub columns: Option<usize>,
}

impl Output {
    pub fn new(mode: Color, json: bool) -> Self {
        let stdout = io::stdout();
        let color = !json
            && env::var_os("NO_COLOR").is_none()
            && match mode {
                Color::Auto => stdout.is_terminal(),
                Color::Always => true,
                Color::Never => false,
            };
        let columns = rustix::termios::tcgetwinsize(&stdout)
            .ok()
            .map(|size| usize::from(size.ws_col))
            .filter(|&cols| cols > 0)
            .or_else(|| {
                env::var("COLUMNS")
                    .ok()?
                    .parse::<usize>()
                    .ok()
                    .filter(|&cols| cols > 0)
            });
        Self {
            json,
            color,
            columns,
        }
    }

    pub fn paint(&self, tone: Tone, text: &str) -> String {
        let code = match tone {
            Tone::Cyan => "36",
            Tone::Dim => "2",
            Tone::Green => "32",
            Tone::Amber => "33",
            Tone::Red => "31",
            Tone::Plain => "",
        };
        if self.color && !code.is_empty() {
            format!("\x1b[{code}m{text}\x1b[0m")
        } else {
            text.into()
        }
    }

    pub fn result(&self, data: &impl Serialize, card: &Card) -> io::Result<()> {
        if self.json {
            self.json_line(data)
        } else {
            writeln!(io::stdout().lock(), "{}", card.render(self))
        }
    }

    pub fn json_line(&self, data: &impl Serialize) -> io::Result<()> {
        let mut stdout = io::stdout().lock();
        serde_json::to_writer(&mut stdout, data)?;
        writeln!(stdout)
    }
}

// Systemd and harness-provided text must stay inside the terminal's text area.
pub fn clean(value: &str) -> String {
    value
        .chars()
        .map(|ch| if ch.is_control() { ' ' } else { ch })
        .collect()
}

enum Row {
    Field(String, String, Tone),
    Section(String),
    Line(String, Tone),
}

pub struct Card {
    title: String,
    rows: Vec<Row>,
}

impl Card {
    pub fn new(title: impl Into<String>) -> Self {
        Self {
            title: title.into(),
            rows: Vec::new(),
        }
    }

    pub fn field(&mut self, label: impl Into<String>, value: impl Into<String>, tone: Tone) {
        self.rows.push(Row::Field(label.into(), value.into(), tone));
    }

    pub fn section(&mut self, title: impl Into<String>) {
        self.rows.push(Row::Section(title.into()));
    }

    pub fn line(&mut self, text: impl Into<String>, tone: Tone) {
        self.rows.push(Row::Line(text.into(), tone));
    }

    pub fn render(&self, output: &Output) -> String {
        let labels = self
            .rows
            .iter()
            .filter_map(|row| match row {
                Row::Field(label, ..) => Some(label.width()),
                _ => None,
            })
            .max()
            .unwrap_or_default();
        let width = self
            .rows
            .iter()
            .map(|row| match row {
                Row::Field(_, value, _) => labels + 2 + value.width(),
                Row::Section(value) | Row::Line(value, _) => value.width(),
            })
            .max()
            .unwrap_or_default()
            .max(self.title.width());
        let width = output
            .columns
            .and_then(|cols| cols.checked_sub(4))
            .filter(|&cols| cols >= labels + 4)
            .map_or(width, |cols| width.min(cols));
        let border = |s: &str| output.paint(Tone::Dim, s);
        let side = border("│");
        let mut rendered = format!("{}\n", border(&format!("╭{}╮", "─".repeat(width + 2))));
        let mut append = |pieces: &[(Tone, &str)], used: usize| {
            rendered.push_str(&format!("{side} "));
            for &(tone, text) in pieces {
                rendered.push_str(&output.paint(tone, text));
            }
            rendered.push_str(&format!("{} {side}\n", " ".repeat(width - used)));
        };
        for part in wrap(&self.title, width) {
            append(&[(Tone::Cyan, part)], part.width());
        }
        for row in &self.rows {
            match row {
                Row::Field(label, value, tone) => {
                    let label_tone = if label.starts_with('-') {
                        Tone::Cyan
                    } else {
                        Tone::Dim
                    };
                    let prefix = format!("{label}{}", " ".repeat(labels + 2 - label.width()));
                    let indent = " ".repeat(prefix.width());
                    for (i, part) in wrap(value, width - prefix.width()).enumerate() {
                        let prefix = if i == 0 { &prefix } else { &indent };
                        append(
                            &[(label_tone, prefix), (*tone, part)],
                            prefix.width() + part.width(),
                        );
                    }
                }
                Row::Section(title) => {
                    append(&[], 0);
                    for part in wrap(title, width) {
                        append(&[(Tone::Cyan, part)], part.width());
                    }
                }
                Row::Line(value, tone) => {
                    for part in wrap(value, width) {
                        append(&[(*tone, part)], part.width());
                    }
                }
            }
        }
        rendered.push_str(&border(&format!("╰{}╯", "─".repeat(width + 2))));
        rendered
    }
}

fn wrap(mut text: &str, width: usize) -> impl Iterator<Item = &str> {
    let mut first = true;
    std::iter::from_fn(move || {
        if !first && text.is_empty() {
            return None;
        }
        first = false;
        if text.width() <= width {
            return Some(std::mem::take(&mut text));
        }
        let mut end = text.len();
        let mut space = None;
        let mut columns = 0;
        for (i, ch) in text.char_indices() {
            columns += unicode_width::UnicodeWidthChar::width(ch).unwrap_or_default();
            if columns > width {
                end = i;
                break;
            }
            if ch == ' ' && i > 0 {
                space = Some(i);
            }
        }
        let (part, rest) = text.split_at(space.unwrap_or(end));
        text = rest.trim_start();
        Some(part)
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cards_align_and_apply_color_only_when_requested() {
        let mut card = Card::new("LiNEBREAK");
        card.field("State", "● Ready", Tone::Green);
        card.field("Name", "日本語", Tone::Cyan);
        let plain = Output {
            json: false,
            color: false,
            columns: None,
        };
        let ansi = Output {
            color: true,
            ..plain
        };
        let text = card.render(&plain);
        assert!(text.contains("│ State  ● Ready │"));
        assert!(!text.contains('\x1b'));
        assert!(
            text.lines()
                .all(|line| line.width() == text.lines().next().unwrap().width())
        );
        let painted = card.render(&ansi);
        assert!(painted.contains("\x1b[32m● Ready\x1b[0m"));
        assert_eq!(
            regex::Regex::new(r"\x1b\[[0-9]+m")
                .unwrap()
                .replace_all(&painted, ""),
            text
        );
    }
}
