// Exit 0 = Mikrofon läuft gerade, 1 = aus
const ms = t => { let n = 0; for (const [, v, u] of t.matchAll(/(\d+)(ms|d|h|m|s)/g)) n += v * { ms: 1, s: 1e3, m: 6e4, h: 36e5, d: 864e5 }[u]; return n; };
const s = process.argv[2] || '', t = s.match(/time=\+(\S+) ago/), d = s.match(/duration=\+(\S+)/);
process.exit(/running/.test(s) || (t && d && ms(t[1]) - ms(d[1]) < 1000) ? 0 : 1);
