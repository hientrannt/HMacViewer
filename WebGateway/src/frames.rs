//! What changed on the screen since the last frame, as JPEG rectangles.
//!
//! The session keeps the whole screen as `0x00RRGGBB` pixels. The browser gets
//! only the parts that changed: the screen is compared tile by tile with the
//! frame sent before, and neighbouring changed tiles are sent as one image.

use jpeg_encoder::{ColorType, Encoder, SamplingFactor};

/// Side of a comparison tile in pixels.
const TILE: usize = 64;
/// More rectangles than this are sent as their bounding box instead.
const MAX_RECTS: usize = 24;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Rect {
    pub x: usize,
    pub y: usize,
    pub w: usize,
    pub h: usize,
}

/// How a rectangle is encoded.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Detail {
    /// Smaller images: coarser, with colour at half resolution.
    Fast,
    /// Text stays crisp: full colour resolution.
    Sharp,
}

/// The frame the browser already has.
#[derive(Default)]
pub struct Differ {
    previous: Vec<u32>,
    width: usize,
    height: usize,
}

impl Differ {
    /// Forgets the last frame, so the next one is sent whole.
    pub fn reset(&mut self) {
        self.previous.clear();
        self.width = 0;
        self.height = 0;
    }

    /// Whether the next frame is sent whole.
    pub fn is_empty(&self) -> bool {
        self.previous.is_empty()
    }

    /// The rectangles of `pixels` that differ from the last frame, which
    /// `pixels` then becomes. The whole screen after a reset or a resize.
    pub fn update(&mut self, pixels: &[u32], width: usize, height: usize) -> Vec<Rect> {
        if width == 0 || height == 0 || pixels.len() != width * height {
            return Vec::new();
        }
        if self.width != width || self.height != height || self.previous.len() != pixels.len() {
            self.previous = pixels.to_vec();
            self.width = width;
            self.height = height;
            return vec![Rect { x: 0, y: 0, w: width, h: height }];
        }
        let mut done: Vec<Rect> = Vec::new();
        let mut open: Vec<Rect> = Vec::new();
        for y0 in (0..height).step_by(TILE) {
            let y1 = (y0 + TILE).min(height);
            let mut next: Vec<Rect> = Vec::new();
            let mut run: Option<usize> = None;
            for x0 in (0..width).step_by(TILE).chain(std::iter::once(width)) {
                let x1 = (x0 + TILE).min(width);
                let dirty = x0 < width && (y0..y1).any(|y| pixels[y * width + x0..y * width + x1] != self.previous[y * width + x0..y * width + x1]);
                match (dirty, run) {
                    (true, None) => run = Some(x0),
                    (false, Some(start)) => {
                        run = None;
                        // A run right below one of the same span grows it.
                        match open.iter().position(|r| r.x == start && r.w == x0 - start) {
                            Some(i) => {
                                let mut r = open.remove(i);
                                r.h += y1 - y0;
                                next.push(r);
                            }
                            None => next.push(Rect { x: start, y: y0, w: x0 - start, h: y1 - y0 }),
                        }
                    }
                    _ => {}
                }
            }
            done.append(&mut open);
            open = next;
        }
        done.append(&mut open);
        for r in &done {
            for y in r.y..r.y + r.h {
                let row = y * width + r.x..y * width + r.x + r.w;
                self.previous[row.clone()].copy_from_slice(&pixels[row]);
            }
        }
        if done.len() > MAX_RECTS {
            let (x0, y0) = (done.iter().map(|r| r.x).min().unwrap(), done.iter().map(|r| r.y).min().unwrap());
            let (x1, y1) = (done.iter().map(|r| r.x + r.w).max().unwrap(), done.iter().map(|r| r.y + r.h).max().unwrap());
            return vec![Rect { x: x0, y: y0, w: x1 - x0, h: y1 - y0 }];
        }
        done
    }
}

/// One rectangle of the screen as a JPEG, or None if it cannot be encoded
/// (JPEG sides are 16 bit).
pub fn jpeg(pixels: &[u32], width: usize, rect: Rect, detail: Detail) -> Option<Vec<u8>> {
    let (w, h) = (u16::try_from(rect.w).ok()?, u16::try_from(rect.h).ok()?);
    if w == 0 || h == 0 || rect.x + rect.w > width || (rect.y + rect.h) * width > pixels.len() {
        return None;
    }
    let mut rgb = Vec::with_capacity(rect.w * rect.h * 3);
    for y in rect.y..rect.y + rect.h {
        for p in &pixels[y * width + rect.x..y * width + rect.x + rect.w] {
            rgb.extend_from_slice(&[(p >> 16) as u8, (p >> 8) as u8, *p as u8]);
        }
    }
    let mut out = Vec::with_capacity(rgb.len() / 8);
    let (quality, sampling) = match detail {
        Detail::Fast => (55, SamplingFactor::R_4_2_0),
        Detail::Sharp => (82, SamplingFactor::R_4_4_4),
    };
    let mut encoder = Encoder::new(&mut out, quality);
    encoder.set_sampling_factor(sampling);
    encoder.encode(&rgb, w, h, ColorType::Rgb).ok()?;
    Some(out)
}

/// The binary message for one rectangle: type 1, then x, y, width and height
/// as little-endian u16, then the JPEG.
pub fn message(rect: Rect, jpeg: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(9 + jpeg.len());
    out.push(1);
    for v in [rect.x, rect.y, rect.w, rect.h] {
        out.extend_from_slice(&(v as u16).to_le_bytes());
    }
    out.extend_from_slice(jpeg);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn screen(width: usize, height: usize) -> Vec<u32> {
        vec![0x202428; width * height]
    }

    #[test]
    fn first_frame_and_resize_send_the_whole_screen() {
        let mut d = Differ::default();
        assert_eq!(d.update(&screen(200, 100), 200, 100), [Rect { x: 0, y: 0, w: 200, h: 100 }]);
        assert_eq!(d.update(&screen(200, 100), 200, 100), []);
        assert_eq!(d.update(&screen(100, 200), 100, 200), [Rect { x: 0, y: 0, w: 100, h: 200 }]);
        d.reset();
        assert_eq!(d.update(&screen(100, 200), 100, 200), [Rect { x: 0, y: 0, w: 100, h: 200 }]);
        assert_eq!(d.update(&[0; 3], 100, 200), [], "a buffer of the wrong size is ignored");
    }

    #[test]
    fn one_changed_pixel_sends_its_tile() {
        let mut d = Differ::default();
        let mut s = screen(200, 100);
        d.update(&s, 200, 100);
        s[70 * 200 + 130] = 0xffffff;
        // Tiles are 64 px; the last column and row are the remainder.
        assert_eq!(d.update(&s, 200, 100), [Rect { x: 128, y: 64, w: 64, h: 36 }]);
        assert_eq!(d.update(&s, 200, 100), [], "the change is sent once");
        s[70 * 200 + 199] = 0xffffff;
        assert_eq!(d.update(&s, 200, 100), [Rect { x: 192, y: 64, w: 8, h: 36 }]);
    }

    #[test]
    fn neighbouring_tiles_merge_and_separate_ones_do_not() {
        let mut d = Differ::default();
        let mut s = screen(640, 320);
        d.update(&s, 640, 320);
        // A 2 x 2 block of tiles, and one tile far away.
        for (x, y) in [(70, 70), (130, 70), (70, 130), (130, 130), (600, 300)] {
            s[y * 640 + x] = 0xff0000;
        }
        let mut rects = d.update(&s, 640, 320);
        rects.sort_by_key(|r| (r.y, r.x));
        assert_eq!(rects, [Rect { x: 64, y: 64, w: 128, h: 128 }, Rect { x: 576, y: 256, w: 64, h: 64 }]);
    }

    #[test]
    fn many_scattered_changes_become_one_box() {
        let mut d = Differ::default();
        let mut s = screen(1280, 1280);
        d.update(&s, 1280, 1280);
        // A checkerboard of changed tiles cannot merge.
        for ty in 0..20 {
            for tx in 0..20 {
                if (tx + ty) % 2 == 0 {
                    s[(ty * 64 + 1) * 1280 + tx * 64 + 1] = 0x00ff00;
                }
            }
        }
        assert_eq!(d.update(&s, 1280, 1280), [Rect { x: 0, y: 0, w: 1280, h: 1280 }]);
    }

    #[test]
    fn jpeg_is_a_jpeg_of_the_rectangle() {
        let s = screen(200, 100);
        for detail in [Detail::Fast, Detail::Sharp] {
            let data = jpeg(&s, 200, Rect { x: 8, y: 4, w: 64, h: 36 }, detail).unwrap();
            assert_eq!(data[..2], [0xff, 0xd8]);
            let mut decoder = jpeg_decoder::Decoder::new(&data[..]);
            decoder.read_info().unwrap();
            let info = decoder.info().unwrap();
            assert_eq!((info.width, info.height), (64, 36));
        }
        assert_eq!(jpeg(&s, 200, Rect { x: 190, y: 0, w: 64, h: 36 }, Detail::Fast), None, "outside the screen");
        let m = message(Rect { x: 300, y: 2, w: 64, h: 36 }, &[9, 9]);
        assert_eq!(m, [1, 44, 1, 2, 0, 64, 0, 36, 0, 9, 9]);
    }
}
