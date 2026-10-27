// Lumina: one Tokyo Night field under the whole strip. Across it drift the square pixels of the
// app's own Home backdrop, sparse behind the headlines and gathering under the screens, mostly
// blue with a few of the active workspace's green. Drawn in panorama coordinates, so the strip
// joins exactly in the store carousel.
import {panoramaGradient, panoramaX} from './studio/shapes.js';

function random(seed) {
  let s = seed >>> 0;
  return () => ((s = (s * 1664525 + 1013904223) >>> 0) / 4294967296);
}

function art(ctx) {
  const {W, H, slides, index} = ctx;
  const unit = Math.max(W, H);
  const landscape = W > H;
  let defs = panoramaGradient(ctx, 'field', ['#14141d', '#191a27', '#15161f', '#1b1c2a', '#16171f', '#1a1b28']);
  let body = `<rect width="${W}" height="${H}" fill="url(#field)"/>`;
  // An indigo light behind each card's screen (the app icon's colour), wide enough to reach the neighbours.
  slides.forEach((_, k) => {
    const cx = panoramaX(ctx, k + (landscape ? .68 : .5)), cy = H * (landscape ? .58 : .74);
    defs += `<radialGradient id="glow${k}" gradientUnits="userSpaceOnUse" cx="${cx}" cy="${cy}" r="${unit * .62}"><stop offset="0" stop-color="#5468f0" stop-opacity=".30"/><stop offset=".55" stop-color="#5468f0" stop-opacity=".07"/><stop offset="1" stop-color="#5468f0" stop-opacity="0"/></radialGradient>`;
    body += `<rect width="${W}" height="${H}" fill="url(#glow${k})"/>`;
  });

  // Pixels on one grid across the whole strip: a cell lights with a chance that grows toward the bottom.
  const cell = Math.round(unit * .0125);
  const gap = Math.max(2, Math.round(cell * .22));
  const total = slides.length * W;
  const rnd = random(4271);
  let pixels = '';
  for (let gy = 0; gy < H; gy += cell) {
    const depth = gy / H;
    for (let gx = 0; gx < total; gx += cell) {
      const r1 = rnd(), r2 = rnd(), r3 = rnd();
      const local = gx - index * W;
      const chance = .006 + .07 * Math.pow(depth, 2.2) * (.7 + .3 * Math.sin(gx / W * 2.4));
      if (r1 > chance || local < -cell || local > W) continue;
      const color = r2 > .9 ? '#9ece6a' : r2 > .78 ? '#bb9af7' : '#7aa2f7';
      const opacity = (.10 + .38 * r3) * (.45 + .55 * depth);
      pixels += `<rect x="${local + gap / 2}" y="${gy + gap / 2}" width="${cell - gap}" height="${cell - gap}" fill="${color}" fill-opacity="${opacity.toFixed(3)}"/>`;
    }
  }
  // Pixels stay out of the copy: faint above the screens on portrait cards, left of the tablet on landscape ones.
  const hush = landscape
    ? `<linearGradient id="hushg" x1="0" y1="0" x2="${W}" y2="0" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="#fff" stop-opacity=".12"/><stop offset=".34" stop-color="#fff" stop-opacity=".12"/><stop offset=".42" stop-color="#fff" stop-opacity="1"/></linearGradient>`
    : `<linearGradient id="hushg" x1="0" y1="0" x2="0" y2="${H}" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="#fff" stop-opacity=".18"/><stop offset=".27" stop-color="#fff" stop-opacity=".18"/><stop offset=".34" stop-color="#fff" stop-opacity="1"/></linearGradient>`;
  defs += `${hush}<mask id="hush" maskUnits="userSpaceOnUse" x="0" y="0" width="${W}" height="${H}"><rect width="${W}" height="${H}" fill="url(#hushg)"/></mask>`;
  body += `<g mask="url(#hush)">${pixels}</g>`;
  defs += `<linearGradient id="dusk" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#07070c" stop-opacity=".35"/><stop offset=".35" stop-color="#07070c" stop-opacity="0"/><stop offset="1" stop-color="#07070c" stop-opacity=".2"/></linearGradient>`;
  return `<defs>${defs}</defs>${body}<rect width="${W}" height="${H}" fill="url(#dusk)"/>`;
}

export default {
  art,

  compose({index, kind, main}) {
    if (index !== 0 || kind === 'readme') return;
    // The app opens the set; later cards carry only their headline.
    main.classList.add('first');
    const brand = document.createElement('div');
    brand.className = 'brand';
    brand.dataset.checkBounds = '';
    brand.innerHTML = '<img src="../../app/web/icons/icon-192.png" alt="">LUMINA';
    main.append(brand);
  },

  /** Bezel and corners follow the frame's width, so small and large screens look like one family. */
  layout({main}) {
    for (const node of main.querySelectorAll('.device:not(.device-frame-none)')) {
      const image = node.querySelector('img'), width = node.clientWidth;
      const landscape = image.naturalWidth > image.naturalHeight;
      const tablet = node.classList.contains('device-frame-tablet');
      node.style.setProperty('--bezel', `${Math.round(width * (landscape ? .012 : tablet ? .018 : .02))}px`);
      node.style.setProperty('--radius', `${Math.round(width * (landscape ? .035 : tablet ? .05 : .09))}px`);
    }
  },

  // Screens may run off the bottom, never off the sides, and most of each stays in view.
  // Landscape tablets stay whole.
  decorate({W, H, devices}) {
    for (const {box, spec} of devices) {
      if (box.left < 0 || box.left + box.width > W + 1) throw new Error(`Screen leaves the side of the card: ${spec.raw}`);
      if (box.top < 0) throw new Error(`Screen leaves the top of the card: ${spec.raw}`);
      const landscapeScreen = box.width > box.height;
      if (landscapeScreen && box.top + box.height > H + 1) throw new Error(`Landscape tablet is cut: ${spec.raw}`);
      if ((H - box.top) / box.height < .6) throw new Error(`Too little of ${spec.raw} is visible`);
    }
  },
};
