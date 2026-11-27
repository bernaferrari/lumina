// Lumina: the strip is one Hyprland desktop. A Waybar spans every card (workspace numbers on the
// left, this card's lit; the clock in the middle), over a Tokyo Night wallpaper glow laid out in
// panorama coordinates so cards join exactly in the store carousel.
import type {Theme, ThemeContext} from 'screenshot-studio';

/** What a card can set in gallery.json: the command its prompt line shows, and whether a README image keeps the Waybar. */
type Fields = {prompt?: string; strip?: boolean};
import {panoramaGradient, panoramaLights} from 'screenshot-studio/shapes';

function art(ctx: ThemeContext<Fields>) {
  const {W, H, slides, index, kind} = ctx;
  const landscape = W > H;
  let defs = panoramaGradient(ctx, 'field', ['#13141c', '#191a26', '#14151d', '#1b1c2a', '#15161e', '#1a1b27']);
  let body = `<rect width="${W}" height="${H}" fill="url(#field)"/>`;
  // Wallpaper light: indigo behind each card's device.
  body += panoramaLights(ctx, [{x: landscape ? .68 : .5, y: landscape ? .58 : .72, r: .6, color: '#5468f0', stops: [[0, .3], [.55, .07], [1, 0]]}], {id: 'glow'});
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
  continuous: true,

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
    if (index !== 0 || kind === 'readme') return;
    main.classList.add('first');
    const brand = document.createElement('div');
    brand.className = 'brand';
    brand.dataset.checkBounds = '';
    brand.innerHTML = '<img src="../../app/web/icons/icon-192.png" alt="">LUMINA';
    main.append(brand);
  },

  /** The focused window's border grows with the frame. */
  layout({main}) {
    for (const node of main.querySelectorAll<HTMLElement>('.device:not(.device-frame-none)')) node.style.setProperty('--ring', `${Math.max(4, Math.round(node.clientWidth * .0065))}px`);
  },
} satisfies Theme<Fields>;
