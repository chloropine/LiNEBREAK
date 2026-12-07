use qrcode::{
    Color, EcLevel, QrCode, QrResult, Version,
    bits::Bits,
    types::{Mode, QrError},
};
use std::io::{self, Write};

const QUIET_ZONE: usize = 1;
const CORRECTION: EcLevel = EcLevel::Q;
const BADGE: [&[u8; 11]; 11] = [
    b"...........",
    b".........#.",
    b".........#.",
    b"....#....#.",
    b"...#.....#.",
    b"..#......#.",
    b".#########.",
    b"..#........",
    b"...#.......",
    b"....#......",
    b"...........",
];

pub fn print(link: &str, force: bool, output: &crate::tui::Output) -> io::Result<()> {
    let stdout = io::stdout();
    let mut out = stdout.lock();
    writeln!(out, "{}\n", output.paint(crate::tui::Tone::Cyan, link))?;
    let Ok(code) = encode(link) else {
        return writeln!(
            out,
            "Pairing link exceeds QR capacity — copy the link above."
        );
    };
    let needed = code.width() + 2 * QUIET_ZONE;
    if let Some(cols) = output.columns
        && cols < needed
        && !force
    {
        return writeln!(
            out,
            "Terminal is {cols} cols wide (QR needs {needed} cols) — zoom out or copy the link above."
        );
    }
    for row in render(&code).lines() {
        if output.color {
            writeln!(out, "\x1b[30;107m{row}\x1b[0m")?;
        } else {
            writeln!(out, "{row}")?;
        }
    }
    Ok(())
}

fn encode(link: &str) -> QrResult<QrCode> {
    // The base64url fragment is byte data. Select the smallest version even at exact capacity.
    for version in (1..=40).map(Version::Normal) {
        let mut bits = Bits::new(version);
        let header = version.mode_bits_count() + Mode::Byte.length_bits_count(version);
        if link.len() <= (bits.max_len(CORRECTION)? - header) / 8 {
            bits.push_byte_data(link.as_bytes())?;
            bits.push_terminator(CORRECTION)?;
            return QrCode::with_bits(bits, CORRECTION);
        }
    }
    Err(QrError::DataTooLong)
}

fn with_badge(code: &QrCode) -> Vec<Color> {
    let mut modules = code.to_colors();
    if !matches!(code.version(), Version::Normal(5..)) {
        return modules;
    }
    let width = code.width();
    let start = width / 2 - BADGE.len() / 2;
    // Replace the entire badge, including any center alignment pattern within it.
    for (dy, row) in BADGE.iter().enumerate() {
        let offset = (start + dy) * width + start;
        for (dx, &pixel) in row.iter().enumerate() {
            modules[offset + dx] = if pixel == b'#' {
                Color::Dark
            } else {
                Color::Light
            };
        }
    }
    modules
}

fn render(code: &QrCode) -> String {
    let modules = with_badge(code);
    let width = code.width();
    let padded = width + 2 * QUIET_ZONE;
    let dark = |x: usize, y: usize| {
        let body = QUIET_ZONE..width + QUIET_ZONE;
        body.contains(&x)
            && body.contains(&y)
            && modules[(y - QUIET_ZONE) * width + x - QUIET_ZONE] == Color::Dark
    };
    let mut rendered = String::new();
    for y in (0..padded).step_by(2) {
        for x in 0..padded {
            rendered.push(match (dark(x, y), dark(x, y + 1)) {
                (true, true) => '█',
                (true, false) => '▀',
                (false, true) => '▄',
                (false, false) => ' ',
            });
        }
        rendered.push('\n');
    }
    rendered
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
    use serde_json::json;

    #[test]
    fn badge_replaces_center_alignment_pattern_with_bordered_glyph() {
        let payload = json!({"code":"a".repeat(22),"urls":["http://192.168.100.100:4097"]});
        let link = format!(
            "https://linebreak.cc/pair#{}",
            URL_SAFE_NO_PAD.encode(payload.to_string())
        );
        let code = encode(&link).unwrap();
        let width = code.width();
        assert_eq!(width, 53);
        let modules = with_badge(&code);
        assert_eq!(modules.len(), width * width);

        let center = width / 2;
        assert!(code.is_functional(center, center));
        assert_eq!(code[(center, center)], Color::Dark);
        assert_eq!(modules[center * width + center], Color::Light);
        for y in 0..width {
            for x in 0..width {
                let expected = if x.abs_diff(center) <= 5 && y.abs_diff(center) <= 5 {
                    let dx = x as isize - center as isize;
                    let dy = y as isize - center as isize;
                    let stem = dx == 4 && (-4..=1).contains(&dy);
                    let shaft = dy == 1 && dx.abs() <= 4;
                    let head = (dy - 1).abs() <= 3 && dx == (dy - 1).abs() - 4;
                    if stem || shaft || head {
                        Color::Dark
                    } else {
                        Color::Light
                    }
                } else {
                    code[(x, y)]
                };
                assert_eq!(modules[y * width + x], expected, "module ({x}, {y})");
            }
        }
        assert_decodes(&code, &link);
    }

    #[test]
    fn badge_decodes_with_multiple_pairing_origins_and_name() {
        let payload = json!({
            "code": "a".repeat(22),
            "urls": ["http://10.0.0.4:4097", "https://linebreak.example"],
            "name": "Dev machine",
        });
        let link = format!(
            "https://linebreak.cc/pair#{}",
            URL_SAFE_NO_PAD.encode(payload.to_string())
        );
        assert_decodes(&encode(&link).unwrap(), &link);
    }

    fn assert_decodes(code: &QrCode, link: &str) {
        // Rasterize the actual terminal cells, with the same one-module outer quiet zone.
        const MODULE_PIXELS: usize = 8;
        let rendered = render(code);
        let columns = code.width() + 2 * QUIET_ZONE;
        let width = columns * MODULE_PIXELS;
        let mut pixels = Vec::new();
        for row in rendered.lines() {
            assert_eq!(row.chars().count(), columns);
            for dark_chars in [['█', '▀'], ['█', '▄']] {
                let line: Vec<u8> = row
                    .chars()
                    .flat_map(|cell| {
                        [if dark_chars.contains(&cell) { 0 } else { 255 }; MODULE_PIXELS]
                    })
                    .collect();
                for _ in 0..MODULE_PIXELS {
                    pixels.extend_from_slice(&line);
                }
            }
        }
        let mut decoder = quircs::Quirc::default();
        let mut found = decoder.identify(width, pixels.len() / width, &pixels);
        let decoded = found.next().unwrap().unwrap().decode().unwrap();
        assert_eq!(decoded.payload, link.as_bytes());
        assert!(found.next().is_none());
    }
}
