// Öffnet die Webseite als Zuschauer und prüft Livebild, Kamerawechsel und Ton.
const p = require('puppeteer-core');
const ok = t => { console.log('OK: ' + t); require('fs').appendFileSync('ok.txt', t + '\n'); };
let failed = false; const bad = t => { failed = true; console.log('::error::FEHLER: ' + t); };
(async () => {
  const b = await p.launch({ executablePath: '/usr/bin/google-chrome', args: ['--no-sandbox', '--autoplay-policy=no-user-gesture-required', '--disable-features=WebRtcHideLocalIpsWithMdns'] });
  const s = await b.newPage();
  await s.goto('http://localhost:8123/#c=TESTTESTTEST');
  const until = async (f, ms, ...a) => { try { await s.waitForFunction(f, { timeout: ms, polling: 500 }, ...a); return true; } catch { return false; } };
  const info = () => s.evaluate(() => ({ status: $('viewStatus').textContent, hint: $('viewHint').textContent, state: view.state, pc: view.link && view.link.pc.connectionState }));
  if (await until(() => $('viewVideo').videoWidth > 0 && view.state.cams, 60000)) ok('Livebild über die Webseite: ' + (await info()).status + ', ' + (await info()).state.cams.map(c => c.name).join(' und '));
  else { bad('kein Livebild: ' + JSON.stringify(await info())); await b.close(); process.exit(1); }
  const front = (await info()).state.cams.find(c => c.name === 'Frontkamera');
  if (front) {
    await s.select('#sCam', front.id);
    await until(id => view.state.camId === id, 10000, front.id);
    const n = () => s.evaluate(async () => [...(await view.link.pc.getStats()).values()].find(x => x.type === 'inbound-rtp' && x.kind === 'video').framesDecoded);
    await new Promise(r => setTimeout(r, 6000)); const a = await n(); await new Promise(r => setTimeout(r, 3000)); const c = await n();
    const i = await info();
    i.state.camId === front.id && c > a && !i.state.error ? ok('Kamerawechsel') : bad('Kamerawechsel: ' + a + ' ' + c + ' ' + JSON.stringify(i));
  }
  const audio = () => s.evaluate(async () => { const x = [...(await view.link.pc.getStats()).values()].find(x => x.type === 'inbound-rtp' && x.kind === 'audio'); return x ? x.packetsReceived : 0; });
  require('fs').writeFileSync('test-out/stumm-pruefen', '');
  await new Promise(r => setTimeout(r, 6000));
  const before = await audio();
  await s.evaluate(() => $('bAudio').click());
  await new Promise(r => setTimeout(r, 15000));
  const after = await audio();
  before === 0 && after > 100 ? ok('Mithören erst nach Knopfdruck (' + after + ' Pakete)') : bad('Mithören: vorher ' + before + ', nachher ' + after + ' ' + JSON.stringify(await info()));
  await s.screenshot({ path: 'test-out/4-webseite.png' });
  require('fs').writeFileSync('test-out/hinweis-pruefen', '');
  await new Promise(r => setTimeout(r, 6000));
  await s.evaluate(() => $('bAudio').click());
  await new Promise(r => setTimeout(r, 5000));
  const x = await audio(); await new Promise(r => setTimeout(r, 4000)); const y = await audio();
  y - x < 5 ? ok('Ton stoppt beim Ausschalten') : bad('Ton läuft weiter: ' + (y - x) + ' Pakete');
  await b.close(); process.exit(failed ? 1 : 0);
})().catch(e => { bad(String(e).slice(0, 300)); process.exit(1); });
