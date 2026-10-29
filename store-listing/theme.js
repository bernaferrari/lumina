// Lumina: the strip is one Hyprland desktop. A Waybar spans every card (workspace numbers on the
// left, this card's lit; the clock in the middle), over a Tokyo Night wallpaper glow laid out in
// panorama coordinates so cards join exactly in the store carousel.
import {panoramaGradient, panoramaX} from './studio/shapes.js';

function art(ctx) {
  const {W, H, slides, index, kind} = ctx;
  const unit = Math.max(W, H);
  const landscape = W > H;
  let defs = panoramaGradient(ctx, 'field', ['#13141c', '#191a26', '#14151d', '#1b1c2a', '#15161e', '#1a1b27']);
  let body = `<rect width="${W}" height="${H}" fill="url(#field)"/>`;
  // Wallpaper light: indigo behind each card's device, a little cyan near the seams.
  slides.forEach((_, k) => {
    const cx = panoramaX(ctx, k + (landscape ? .68 : .5)), cy = H * (landscape ? .58 : .72);
    defs += `<radialGradient id="glow${k}" gradientUnits="userSpaceOnUse" cx="${cx}" cy="${cy}" r="${unit * .6}"><stop offset="0" stop-color="#5468f0" stop-opacity=".30"/><stop offset=".55" stop-color="#5468f0" stop-opacity=".07"/><stop offset="1" stop-color="#5468f0" stop-opacity="0"/></radialGradient>`;
    body += `<rect width="${W}" height="${H}" fill="url(#glow${k})"/>`;
  });
  if (kind === 'readme' && !ctx.slide.strip) return `<defs>${defs}</defs>${body}`;

  // The Waybar: one continuous strip across the cards, with this card's workspace lit.
  const bar = landscape ? 54 : 64;
  body += `<rect width="${W}" height="${bar}" fill="#0f1017" fill-opacity=".92"/><rect y="${bar}" width="${W}" height="2" fill="#2a2e45"/>`;
  const size = bar * .62, gap = bar * .2, left = index === 0 && kind !== 'readme' ? 200 : 32;
  let x = left;
  const font = `font-family="LuminaMono, monospace" font-size="${bar * .4}"`;
  slides.forEach((_, k) => {
    const on = k === index;
    body += `<rect x="${x}" y="${(bar - size) / 2}" width="${size}" height="${size}" rx="6" fill="${on ? '#9ece6a' : 'none'}" stroke="${on ? '#9ece6a' : '#3b4261'}" stroke-width="2"/>`;
    body += `<text x="${x + size / 2}" y="${bar / 2}" dy=".36em" text-anchor="middle" ${font} font-weight="700" fill="${on ? '#15161e' : '#7a83b0'}">${k + 1}</text>`;
    x += size + gap;
  });
  // The clock sits in the middle where there is room; on a narrow card it moves to the right and the tray goes.
  if (W > 1500) {
    body += `<text x="${W / 2}" y="${bar / 2}" dy=".36em" text-anchor="middle" ${font} fill="#c0caf5">Tue 9:41</text>`;
    body += `<text x="${W - 32}" y="${bar / 2}" dy=".36em" text-anchor="end" ${font} fill="#7a83b0">wifi   100%</text>`;
  } else {
    body += `<text x="${W - 32}" y="${bar / 2}" dy=".36em" text-anchor="end" ${font} fill="#c0caf5">Tue 9:41</text>`;
  }
  return `<defs>${defs}</defs>${body}`;
}

export default {
  art,

  compose({index, kind, slide, main}) {
    // A card without a headline (the README trio, under its own section heading) has no copy window.
    const header = main.querySelector('header');
    if (header && !header.querySelector('h1')?.textContent.trim()) { header.remove(); return; }
    // A prompt line where a terminal window would have its title: where we are, what we ran.
    if (header && slide.prompt) {
      const prompt = document.createElement('div');
      prompt.className = 'prompt';
      prompt.innerHTML = `~/lumina <b>❯</b> ${slide.prompt}`;
      header.prepend(prompt);
    }
    if (slide.identity) {
      main.querySelector('header')?.remove();
      const id = document.createElement('div');
      id.className = 'identity';
      id.dataset.checkBounds = '';
      id.innerHTML = '<img src="../../app/web/icons/icon-512.png" alt=""><span>Lumina</span><small>~ <b>❯</b> omarchy, anywhere</small>';
      main.append(id);
    }
    if (index !== 0 || kind === 'readme') return;
    main.classList.add('first');
    const brand = document.createElement('div');
    brand.className = 'brand';
    brand.dataset.checkBounds = '';
    brand.innerHTML = '<img src="../../app/web/icons/icon-192.png" alt="">LUMINA';
    main.append(brand);
  },

  /** Bezel and corners follow the frame's width, so phones and tablets look like one family. */
  layout({main}) {
    for (const node of main.querySelectorAll('.device:not(.device-frame-none)')) {
      const image = node.querySelector('img'), width = node.clientWidth;
      const landscape = image.naturalWidth > image.naturalHeight;
      const tablet = node.classList.contains('device-frame-tablet');
      node.style.setProperty('--bezel', `${Math.round(width * (landscape ? .010 : tablet ? .016 : .018))}px`);
      node.style.setProperty('--radius', `${Math.round(width * (landscape ? .032 : tablet ? .048 : .088))}px`);
      node.style.setProperty('--ring', `${Math.max(4, Math.round(width * .0065))}px`);
    }
  },

  // Screens may run off the top or bottom, never off the sides; most of each stays in view.
  decorate({W, H, slide, devices, main}) {
    // Captions mark their key word like the headlines: *word* turns green.
    for (const span of main.querySelectorAll('.device-label span')) {
      span.innerHTML = span.textContent.replace(/[&<>]/g, c => `&#${c.charCodeAt(0)};`).replace(/\*([^*]+)\*/g, '<em>$1</em>');
    }
    for (const {box, spec} of devices) {
      if (box.left < 0 || box.left + box.width > W + 1) {
        if (!/room/.test(slide.layout || '')) throw new Error(`Screen leaves the side of the card: ${spec.raw}`);
      }
      const visible = Math.min(box.top + box.height, H) - Math.max(box.top, 0);
      if (visible / box.height < .45) throw new Error(`Too little of ${spec.raw} is visible`);
      if (box.width > box.height && box.top + box.height > H + 1 && !/room/.test(slide.layout || '')) {
        throw new Error(`Landscape tablet is cut: ${spec.raw}`);
      }
    }
  },
};
