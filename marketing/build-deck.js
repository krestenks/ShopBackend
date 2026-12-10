const pptxgen = require("pptxgenjs");
const React = require("react");
const ReactDOMServer = require("react-dom/server");
const sharp = require("sharp");
const fi = require("react-icons/fi");

const NAVY = "0F172A", NAVY2 = "1E293B", SKY = "38BDF8", SKYD = "0284C7", INK = "0F172A",
  MUTED = "55627A", TINT = "F1F7FC", LINE = "E2E8F0", WHITE = "FFFFFF", SOFT = "C3CAD8";
const HEAD = "Calibri", BODY = "Calibri";
const OUT = "C:/Users/krest/IdeaProjects/ShopBackend/marketing/ShopManager-presentation.pptx";

async function icon(Comp, color) {
  const svg = ReactDOMServer.renderToStaticMarkup(React.createElement(Comp, { size: 256, color: "#" + color }));
  const buf = await sharp(Buffer.from(svg)).resize(256, 256).png().toBuffer();
  return "image/png;base64," + buf.toString("base64");
}

(async () => {
  const pres = new pptxgen();
  pres.layout = "LAYOUT_WIDE"; // 13.33 x 7.5
  pres.title = "ShopManager - phone and booking for appointment shops";
  pres.company = "KKS Tech";
  const W = 13.33, M = 0.75;

  const T = (s, text, o) => s.addText(text, Object.assign({ isTextBox: true, margin: 0, fontFace: BODY, color: INK, valign: "top" }, o));
  const iconDot = async (s, Comp, x, y, d = 0.62, bg = NAVY, fg = SKY) => {
    s.addShape(pres.shapes.OVAL, { x, y, w: d, h: d, fill: { color: bg }, line: { color: bg, width: 0 } });
    s.addImage({ data: await icon(Comp, fg), x: x + d * 0.26, y: y + d * 0.26, w: d * 0.48, h: d * 0.48 });
  };
  const brand = (s, dark) => {
    s.addShape(pres.shapes.ROUNDED_RECTANGLE, { x: M, y: 0.5, w: 0.5, h: 0.5, rectRadius: 0.1, fill: { color: SKY }, line: { color: SKY, width: 0 } });
    s.addText("KKS", { isTextBox: true, x: M, y: 0.5, w: 0.5, h: 0.5, margin: 0, align: "center", valign: "middle", fontFace: HEAD, fontSize: 11, bold: true, color: NAVY });
    T(s, "ShopManager", { x: M + 0.65, y: 0.5, w: 4, h: 0.5, valign: "middle", fontSize: 14, bold: true, color: dark ? WHITE : INK });
  };
  const footer = (s, n) => {
    T(s, "KKS Tech  ·  ShopManager", { x: M, y: 6.95, w: 5, h: 0.3, fontSize: 10, color: MUTED });
    T(s, String(n), { x: W - M - 1, y: 6.95, w: 1, h: 0.3, fontSize: 10, color: MUTED, align: "right" });
  };
  const title = (s, eyebrow, text) => {
    T(s, eyebrow.toUpperCase(), { x: M, y: 0.6, w: 11, h: 0.3, fontSize: 12, bold: true, color: SKYD, charSpacing: 3 });
    T(s, text, { x: M, y: 0.95, w: W - 2 * M, h: 0.9, fontFace: HEAD, fontSize: 36, bold: true, valign: "middle" });
  };

  // Phone mockup built from shapes. All data shown is fictitious.
  const phone = (s, x, y) => {
    const w = 3.0, h = 5.9;
    s.addShape(pres.shapes.ROUNDED_RECTANGLE, { x, y, w, h, rectRadius: 0.38, fill: { color: "020617" }, line: { color: "334155", width: 1 },
      shadow: { type: "outer", color: "000000", blur: 18, offset: 6, angle: 90, opacity: 0.35 } });
    const sx = x + 0.13, sy = y + 0.13, sw = w - 0.26, sh = h - 0.26;
    s.addShape(pres.shapes.ROUNDED_RECTANGLE, { x: sx, y: sy, w: sw, h: sh, rectRadius: 0.28, fill: { color: "F8FAFC" }, line: { color: "F8FAFC", width: 0 } });
    s.addShape(pres.shapes.ROUNDED_RECTANGLE, { x: sx, y: sy, w: sw, h: 0.6, rectRadius: 0.28, fill: { color: NAVY }, line: { color: NAVY, width: 0 } });
    s.addShape(pres.shapes.RECTANGLE, { x: sx, y: sy + 0.35, w: sw, h: 0.5, fill: { color: NAVY }, line: { color: NAVY, width: 0 } });
    T(s, "Demo Studio", { x: sx + 0.2, y: sy + 0.17, w: 2.3, h: 0.3, fontSize: 13, bold: true, color: WHITE });
    s.addShape(pres.shapes.OVAL, { x: sx + 0.2, y: sy + 0.56, w: 0.09, h: 0.09, fill: { color: "4ADE80" }, line: { color: "4ADE80", width: 0 } });
    T(s, "Open · 3 on duty", { x: sx + 0.36, y: sy + 0.49, w: 2.2, h: 0.24, fontSize: 9, color: "A7B0C0", valign: "middle" });
    // incoming call card
    const cx = sx + 0.15, cy = sy + 1.02, cw = sw - 0.3;
    s.addShape(pres.shapes.ROUNDED_RECTANGLE, { x: cx, y: cy, w: cw, h: 1.72, rectRadius: 0.12, fill: { color: WHITE }, line: { color: LINE, width: 0.75 } });
    T(s, "INCOMING CALL", { x: cx + 0.15, y: cy + 0.13, w: 2, h: 0.2, fontSize: 8, bold: true, color: SKYD, charSpacing: 2 });
    T(s, "Maria K.", { x: cx + 0.15, y: cy + 0.36, w: 2.2, h: 0.35, fontSize: 16, bold: true });
    T(s, "Returning customer · 4 visits\n+45 •• •• 01 23", { x: cx + 0.15, y: cy + 0.73, w: 2.3, h: 0.42, fontSize: 9, color: MUTED });
    const bw = (cw - 0.4) / 2;
    [["Decline", "DC2626", cx + 0.15], ["Answer", "16A34A", cx + 0.25 + bw]].forEach(([t, c, bx]) =>
      s.addText(t, { isTextBox: true, shape: pres.shapes.ROUNDED_RECTANGLE, rectRadius: 0.16, x: bx, y: cy + 1.24, w: bw, h: 0.33, margin: 0,
        fill: { color: c }, line: { color: c, width: 0 }, align: "center", valign: "middle", fontFace: BODY, fontSize: 10, bold: true, color: WHITE }));
    T(s, "TODAY", { x: cx + 0.05, y: cy + 1.88, w: 2, h: 0.2, fontSize: 8, bold: true, color: MUTED, charSpacing: 2 });
    const rows = [["10:00", "Jonas P.", "60 min · Anna", "Done", "DCFCE7", "166534"],
                  ["11:30", "Sofie L.", "90 min · Mia", "Started", "FEF3C7", "92400E"],
                  ["14:00", "Maria K.", "60 min · Anna", "Waiting", "E0F2FE", "075985"]];
    rows.forEach((r, i) => {
      const ry = cy + 2.14 + i * 0.6;
      s.addShape(pres.shapes.ROUNDED_RECTANGLE, { x: cx, y: ry, w: cw, h: 0.5, rectRadius: 0.08, fill: { color: WHITE }, line: { color: LINE, width: 0.75 } });
      T(s, r[0], { x: cx + 0.12, y: ry, w: 0.5, h: 0.5, fontSize: 9.5, bold: true, valign: "middle" });
      T(s, [{ text: r[1], options: { fontSize: 9.5, color: INK, breakLine: true } }, { text: r[2], options: { fontSize: 8, color: MUTED } }],
        { x: cx + 0.65, y: ry, w: 1.15, h: 0.5, valign: "middle" });
      s.addText(r[3], { isTextBox: true, shape: pres.shapes.ROUNDED_RECTANGLE, rectRadius: 0.1, x: cx + cw - 0.78, y: ry + 0.14, w: 0.66, h: 0.22, margin: 0,
        fill: { color: r[4] }, line: { color: r[4], width: 0 }, align: "center", valign: "middle", fontFace: BODY, fontSize: 7.5, bold: true, color: r[5] });
    });
    s.addText("Booking confirmed: today 14:00 at Demo Studio, Example Street 1. See you soon!", { isTextBox: true, shape: pres.shapes.ROUNDED_RECTANGLE, rectRadius: 0.1,
      x: cx + 0.45, y: cy + 3.98, w: cw - 0.45, h: 0.58, margin: [3, 7, 3, 7], fill: { color: SKYD }, line: { color: SKYD, width: 0 },
      fontFace: BODY, fontSize: 8.5, color: WHITE, valign: "middle" });
  };

  // ---------- 1. Title ----------
  let s = pres.addSlide(); s.background = { color: NAVY };
  s.addShape(pres.shapes.OVAL, { x: -3.2, y: -3.6, w: 8, h: 8, fill: { color: SKY, transparency: 88 }, line: { color: NAVY, width: 0 } });
  brand(s, true);
  T(s, "PHONE + BOOKING FOR APPOINTMENT SHOPS", { x: M, y: 2.05, w: 8, h: 0.3, fontSize: 13, bold: true, color: SKY, charSpacing: 4 });
  T(s, [{ text: "Every call answered.", options: { color: WHITE, breakLine: true } }, { text: "Every booking confirmed.", options: { color: SKY } }],
    { x: M, y: 2.5, w: 8.2, h: 1.9, fontFace: HEAD, fontSize: 48, bold: true, valign: "middle" });
  T(s, "ShopManager turns your team's mobile phones into the shop's phone line, SMS inbox and appointment book.",
    { x: M, y: 4.65, w: 7.2, h: 0.9, fontSize: 18, color: SOFT });
  T(s, "KKS Tech  ·  kkstech.warpfactor.dk", { x: M, y: 6.6, w: 6, h: 0.3, fontSize: 12, color: "A7B0C0" });
  phone(s, 9.45, 0.8);
  s.addNotes("Opening. One sentence: ShopManager makes the shop's phone number, text messages and appointment book live in one app on the staff's own phones. The screen on the right shows sample data only.");

  // ---------- 2. Problem ----------
  s = pres.addSlide(); s.background = { color: WHITE };
  title(s, "The problem", "A missed call is a missed booking");
  const probs = [
    [fi.FiPhoneMissed, "The shop phone rings while everyone is busy", "Staff are with customers. The phone sits at the counter and the caller gives up."],
    [fi.FiSmartphone, "Bookings are scattered across private phones", "Calls, texts and notes live on whichever phone happened to answer."],
    [fi.FiHelpCircle, "Nobody knows who called", "No shared history, no confirmation to the customer, no overview for the owner."],
  ];
  for (let i = 0; i < 3; i++) {
    const x = M + i * 4.03, cw = 3.77;
    s.addShape(pres.shapes.ROUNDED_RECTANGLE, { x, y: 2.3, w: cw, h: 3.7, rectRadius: 0.14, fill: { color: TINT }, line: { color: TINT, width: 0 } });
    await iconDot(s, probs[i][0], x + 0.35, 2.65, 0.75);
    T(s, probs[i][1], { x: x + 0.35, y: 3.65, w: cw - 0.7, h: 0.95, fontFace: HEAD, fontSize: 20, bold: true });
    T(s, probs[i][2], { x: x + 0.35, y: 4.7, w: cw - 0.7, h: 1.1, fontSize: 15, color: MUTED });
  }
  footer(s, 2);
  s.addNotes("Set up the pain the audience already knows: the shop phone is a single device in a single place, and the people who should answer it are busy doing the actual work.");

  // ---------- 3. How it works ----------
  s = pres.addSlide(); s.background = { color: WHITE };
  title(s, "How it works", "One shop number. Every phone on duty.");
  const steps = [
    [fi.FiPhoneIncoming, "Customer calls or texts", "Your shop's normal mobile number. Nothing changes for the customer."],
    [fi.FiUsers, "Everyone on duty rings", "All staff who are on duty get the call at once. First to answer takes it."],
    [fi.FiCalendar, "Book in the app", "Choose employee, service and time slot while still on the call."],
    [fi.FiCheckCircle, "Customer gets an SMS", "A confirmation with time and address is sent automatically."],
  ];
  const sw4 = 2.6, gap = (W - 2 * M - 4 * sw4) / 3;
  for (let i = 0; i < 4; i++) {
    const x = M + i * (sw4 + gap);
    await iconDot(s, steps[i][0], x, 2.55, 1.0);
    if (i < 3) s.addShape(pres.shapes.LINE, { x: x + 1.2, y: 3.05, w: sw4 + gap - 1.4, h: 0, line: { color: "94A3B8", width: 1.5, dashType: "dash", endArrowType: "triangle" } });
    T(s, "STEP " + (i + 1), { x, y: 3.85, w: sw4, h: 0.25, fontSize: 11, bold: true, color: SKYD, charSpacing: 3 });
    T(s, steps[i][1], { x, y: 4.15, w: sw4, h: 0.45, fontFace: HEAD, fontSize: 19, bold: true });
    T(s, steps[i][2], { x, y: 4.7, w: sw4, h: 1.3, fontSize: 14.5, color: MUTED });
  }
  footer(s, 3);
  s.addNotes("Walk through a single call from ring to confirmation. Stress that the customer keeps using an ordinary mobile number, and that the caller hears a busy tone rather than endless ringing if the person covering is already on a call.");

  // ---------- 4. The app ----------
  s = pres.addSlide(); s.background = { color: WHITE };
  title(s, "In the app", "The whole front desk in one app");
  phone(s, M + 0.5, 2.15);
  const feats = [
    [fi.FiPhone, "Calls", "Answer and make calls on the shop number. Call log, opening hours and number blocking."],
    [fi.FiMessageSquare, "SMS", "Two-way texts the whole team can see, with automatic translation of incoming messages."],
    [fi.FiCalendar, "Bookings", "Day calendar per employee, services with price and duration, status from waiting to done."],
    [fi.FiUser, "Customers", "Callers are recognised, with their bookings, calls and messages in one place."],
  ];
  for (let i = 0; i < 4; i++) {
    const y = 2.2 + i * 1.12;
    await iconDot(s, feats[i][0], 5.2, y, 0.7);
    T(s, feats[i][1], { x: 6.15, y: y - 0.04, w: 6.4, h: 0.35, fontFace: HEAD, fontSize: 19, bold: true });
    T(s, feats[i][2], { x: 6.15, y: y + 0.33, w: 6.4, h: 0.6, fontSize: 14.5, color: MUTED });
  }
  T(s, "Screen shows sample data. All names and numbers are fictitious.", { x: 5.2, y: 6.95, w: 6.5, h: 0.3, fontSize: 10, color: MUTED });
  T(s, "4", { x: W - M - 1, y: 6.95, w: 1, h: 0.3, fontSize: 10, color: MUTED, align: "right" });
  s.addNotes("This is the slide to demo live if possible. Everything on the mock screen is invented sample data.");

  // ---------- 5. For owners ----------
  s = pres.addSlide(); s.background = { color: WHITE };
  title(s, "For the owner", "See how the shop is doing");
  // chart of illustrative data
  s.addShape(pres.shapes.ROUNDED_RECTANGLE, { x: M, y: 2.2, w: 6.3, h: 4.3, rectRadius: 0.14, fill: { color: TINT }, line: { color: TINT, width: 0 } });
  s.addChart(pres.charts.BAR, [{ name: "Earnings (kr)", labels: ["Anna", "Mia", "Lukas", "Emma"], values: [18400, 15200, 12900, 9600] }], {
    x: M + 0.2, y: 2.35, w: 5.9, h: 3.7, barDir: "col", chartColors: [SKYD], showTitle: true, title: "Earnings per employee, sample week (kr)",
    titleFontFace: BODY, titleFontSize: 13, titleColor: INK, showValue: true, dataLabelPosition: "outEnd", dataLabelColor: INK, dataLabelFontSize: 11,
    dataLabelFormatCode: "#,##0", catAxisLabelColor: MUTED, valAxisLabelColor: MUTED, catAxisLabelFontSize: 12, valAxisLabelFontSize: 10,
    valGridLine: { color: LINE, size: 0.75 }, catGridLine: { style: "none" }, showLegend: false, barGapWidthPct: 70, valAxisNumFmt: "#,##0",
  });
  T(s, "Illustrative figures, not real shop data.", { x: M + 0.3, y: 6.1, w: 5.5, h: 0.3, fontSize: 10, color: MUTED });
  const own = [
    [fi.FiBarChart2, "Earnings reports", "Per employee and per shop, exported to Excel or PDF."],
    [fi.FiToggleRight, "Duty at a glance", "See who is on duty. Staff switch themselves on and off."],
    [fi.FiMapPin, "Several shops, one team", "One manager can cover calls and bookings for more than one shop."],
  ];
  for (let i = 0; i < 3; i++) {
    const y = 2.4 + i * 1.4;
    await iconDot(s, own[i][0], 7.6, y, 0.7);
    T(s, own[i][1], { x: 8.55, y: y - 0.04, w: 4, h: 0.35, fontFace: HEAD, fontSize: 19, bold: true });
    T(s, own[i][2], { x: 8.55, y: y + 0.33, w: 4, h: 0.8, fontSize: 14.5, color: MUTED });
  }
  footer(s, 5);
  s.addNotes("The chart uses made-up names and amounts purely to show what the report looks like.");

  // ---------- 6. Private & dependable ----------
  s = pres.addSlide(); s.background = { color: WHITE };
  title(s, "Private and dependable", "Your customers' data stays in your shop");
  const priv = [
    [fi.FiHardDrive, "Runs on your own box", "A small unit in the shop holds the SIM card and all customer data."],
    [fi.FiLock, "Encrypted private network", "Staff phones reach the box over a private, encrypted connection built into the app."],
    [fi.FiTrash2, "Old data deletes itself", "Messages and inactive customer records are removed automatically after a set period."],
    [fi.FiActivity, "Watches its own health", "The system checks itself every minute and alerts you if a line or a phone drops out."],
  ];
  for (let i = 0; i < 4; i++) {
    const cw = 5.78, x = M + (i % 2) * (cw + 0.27), y = 2.2 + Math.floor(i / 2) * 2.2;
    s.addShape(pres.shapes.ROUNDED_RECTANGLE, { x, y, w: cw, h: 1.93, rectRadius: 0.14, fill: { color: TINT }, line: { color: TINT, width: 0 } });
    await iconDot(s, priv[i][0], x + 0.35, y + 0.4, 0.8);
    T(s, priv[i][1], { x: x + 1.45, y: y + 0.35, w: cw - 1.8, h: 0.4, fontFace: HEAD, fontSize: 19, bold: true });
    T(s, priv[i][2], { x: x + 1.45, y: y + 0.8, w: cw - 1.8, h: 0.9, fontSize: 14.5, color: MUTED });
  }
  footer(s, 6);
  s.addNotes("Be precise here: the customer database and messages live on the box in the shop. Retention periods are configurable. Avoid promising 'no internet services at all'.");

  // ---------- 7. Close ----------
  s = pres.addSlide(); s.background = { color: NAVY };
  s.addShape(pres.shapes.OVAL, { x: 8.5, y: 3.2, w: 8, h: 8, fill: { color: SKY, transparency: 90 }, line: { color: NAVY, width: 0 } });
  brand(s, true);
  T(s, "Want to see it in your shop?", { x: M, y: 2.3, w: 11, h: 1.0, fontFace: HEAD, fontSize: 44, bold: true, color: WHITE, valign: "middle" });
  T(s, "We set up the box and your phones, and show your team how it works.", { x: M, y: 3.45, w: 9, h: 0.5, fontSize: 20, color: SOFT });
  s.addText("kkstech.warpfactor.dk", { isTextBox: true, shape: pres.shapes.ROUNDED_RECTANGLE, rectRadius: 0.3, x: M, y: 4.5, w: 3.9, h: 0.7, margin: 0,
    fill: { color: SKY }, line: { color: SKY, width: 0 }, align: "center", valign: "middle", fontFace: BODY, fontSize: 20, bold: true, color: NAVY });
  T(s, "KKS Tech  ·  Augustenborg, Denmark  ·  CVR 46322177", { x: M, y: 6.6, w: 9, h: 0.3, fontSize: 12, color: "A7B0C0" });
  s.addNotes("Close with the ask: a demonstration in their own shop.");

  await pres.writeFile({ fileName: OUT });
  console.log("wrote", OUT);
})();
