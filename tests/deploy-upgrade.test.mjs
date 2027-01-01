// Host reference for stdlib/core/deploy_upgrade.atto and its vectors. Whole
// schemas are also compared with a model that only asks where each new value
// comes from, and mail with a mailbox simulation.
// Regenerate the vectors with: node tests/deploy-upgrade.test.mjs --write
import assert from 'node:assert/strict';
import {readFileSync, writeFileSync} from 'node:fs';
import test from 'node:test';

const FILE = new URL('../contracts/v1/hot-deploy/upgrade-vectors-v1.txt', import.meta.url);
const CARRY = 0, INITIALIZE = 1, UNSOURCED = 2, REMOVED = 3, RETYPED = 4;
const REFUSED = 0, KEEP_HEAP = 1, UPGRADE = 2, DOWNGRADE = 3, DERIVED = 4;
const SWITCH = 0, WAIT = 1, STAY = 2;
const BIT = [0, 1];

const first = (rules, otherwise) => rules.find(([hit]) => hit)?.[1] ?? otherwise;
const rules = {
  image: ([fields, slots, control, flags]) =>
    Number(fields > 0 && fields <= slots && slots < 4097 && control !== 0 && [0, 1].includes(flags)),
  seam: ([pa, ca, fa, pb, cb, fb]) => Number(pa === pb && ca === cb && fa + fb === 0),
  heap: ([sa, na, ca, sb, nb, cb]) => Number(String([sa, na, ca]) === String([sb, nb, cb])),
  old: ([inNew, sameType]) => first([[!inNew, REMOVED], [!sameType, RETYPED]], CARRY),
  new: ([inOld, constant]) => first([[inOld, CARRY], [constant, INITIALIZE]], UNSOURCED),
  plan: ([seam, heap, up, down, derivable]) =>
    first([[!seam, REFUSED], [heap, KEEP_HEAP], [up, UPGRADE], [down, DOWNGRADE], [derivable, DERIVED]], REFUSED),
  return: ([back]) => Number([KEEP_HEAP, UPGRADE, DOWNGRADE].includes(back)),
  traffic: ([now, next, back]) => {
    const inRange = [now, next].every(bps => bps >= 0 && bps <= 10000);
    return Number(inRange && (back === 1 || (next >= now && next % 10000 === 0)));
  },
  failure: ([kept, image]) => Number(kept === image),
  mail: ([old, elapsed, limit]) =>
    first([[Math.min(old, elapsed, limit) < 0, STAY], [old === 0, SWITCH], [elapsed >= limit, STAY]], WAIT),
};

const product = (...lists) => lists.reduce((rows, list) => rows.flatMap(row => list.map(v => [...row, v])), [[]]);
const inputs = {
  image: product([-1, 0, 1, 2, 4096, 4097], [-1, 0, 1, 2, 4096, 4097], [-1, 0, 1], [-1, 0, 1, 2]),
  seam: product([7, 8], [7, 8], BIT, [7, 8], [7, 8], BIT),
  heap: product([1, 2], [1, 2], [1, 2], [1, 2], [1, 2], [1, 2]),
  old: product(BIT, BIT),
  new: product(BIT, BIT),
  plan: product(BIT, BIT, BIT, BIT, BIT),
  return: product([-1, 0, 1, 2, 3, 4, 5]),
  traffic: product([-1, 0, 1, 9999, 10000, 10001], [-1, 0, 1, 9999, 10000, 10001], BIT),
  failure: product([-1, 0, 1], [-1, 0, 1]),
  mail: product([-1, 0, 1, 2], [-1, 0, 1, 4, 5], [-1, 0, 1, 5]),
};

const HEADER = `# Atto hot-upgrade vectors v1 (stdlib/core/deploy_upgrade.atto).
# Image a is the running one, b the candidate. Booleans are 0 and 1.
# image fields slots control flags valid
# seam protocol_a control_a flags_a protocol_b control_b flags_b compatible
# heap schema_a fields_a slots_a schema_b fields_b slots_b kept
# old in_new same_type result
# new in_old has_constant result
#   result: 0 CARRY, 1 INITIALIZE, 2 UNSOURCED, 3 REMOVED, 4 RETYPED
# plan seam keeps_heap upgrade_from downgrade_to derivable result
#   result: 0 REFUSED, 1 KEEP_HEAP, 2 UPGRADE, 3 DOWNGRADE, 4 DERIVED
# return plan_back can_return
# traffic current_bps next_bps can_return allowed
# failure kept_schema image_schema accepted
# mail old_mail elapsed limit result
#   result: 0 SWITCH, 1 WAIT, 2 STAY
# Every Atto backend must match exactly.
`;
const rows = Object.entries(inputs).flatMap(([name, list]) => list.map(v => [name, ...v, rules[name](v)]));
const render = () => HEADER + rows.map(r => r.join(' ')).join('\n') + '\n';

if (process.argv.includes('--write')) writeFileSync(FILE, render());

test('vectors match the rule table and reach every result', () => {
  assert.equal(readFileSync(FILE, 'utf8'), render());
  const reached = name => [...new Set(rows.filter(r => r[0] === name).map(r => r.at(-1)))].sort();
  assert.deepEqual(reached('plan'), [REFUSED, KEEP_HEAP, UPGRADE, DOWNGRADE, DERIVED]);
  assert.deepEqual([...reached('old'), ...reached('new')].sort(), [CARRY, CARRY, INITIALIZE, UNSOURCED, REMOVED, RETYPED].sort());
  assert.deepEqual(reached('mail'), [SWITCH, WAIT, STAY]);
  for (const name of ['image', 'seam', 'heap', 'return', 'traffic', 'failure']) assert.deepEqual(reached(name), [0, 1], name);
});

// The guest walks the same rows in the same order.
test('the guest expects the checksum of the published results', () => {
  const sum = rows.reduce((s, r) => (s * 31 + r.at(-1) + 1) % 1000003, 0);
  const guest = readFileSync(new URL('./fixtures/guests/deploy_upgrade.atto', import.meta.url), 'utf8');
  assert.match(guest, new RegExp(`vectors\\(\\) != ${sum} `), `checksum is ${sum}`);
});

// Every schema of up to 2 fields from 2 names, 2 types, constant or not.
const field = product(['x', 'y'], ['int', 'bool'], BIT).map(([name, type, constant]) => ({name, type, constant}));
const schemas = [...field.map(f => [f]), ...product(field, field).filter(([f, g]) => f.name !== g.name)];

function derivable(from, to, rule = rules) {
  const answers = [
    ...from.map(f => { const g = to.find(t => t.name === f.name); return rule.old([Number(!!g), Number(g?.type === f.type)]); }),
    ...to.map(t => rule.new([Number(from.some(f => f.name === t.name)), t.constant]))];
  return answers.every(a => a === CARRY || a === INITIALIZE);
}
// Model: run it on values tagged with their type. No old value may be lost,
// and every new field must hold a value of its own type.
function works(from, to) {
  const old = new Map(from.map(f => [f.name, f.type])), used = new Set();
  return to.every(t => {
    if (old.has(t.name)) { used.add(t.name); return old.get(t.name) === t.type; }
    return t.constant === 1;
  }) && used.size === old.size;
}
const disagreements = rule => product(schemas, schemas).filter(([a, b]) => derivable(a, b, rule) !== works(a, b)).length;

test('field answers add up to a migration that works', () => {
  assert.equal(disagreements(rules), 0);
  const accepted = product(schemas, schemas).filter(([a, b]) => works(a, b)).length;
  assert.ok(accepted > 0 && accepted < schemas.length ** 2);
  const broken = {
    'removal ignored': {...rules, old: v => rules.old(v) === REMOVED ? CARRY : rules.old(v)},
    'type ignored': {...rules, old: v => rules.old(v) === RETYPED ? CARRY : rules.old(v)},
    'missing constant ignored': {...rules, new: () => INITIALIZE},
  };
  for (const [name, rule] of Object.entries(broken)) assert.ok(disagreements(rule) > 0, name);
});

// Mailbox of up to 5 messages; `o` is one the candidate cannot read.
function upgrade(mailbox, limit, rule) {
  const log = [];
  for (let at = 0; ; ++at) {
    const step = rule([[...mailbox.slice(at)].filter(m => m === 'o').length, at, limit]);
    if (step !== WAIT) return {log, rest: mailbox.slice(at), version: step === SWITCH ? 'new' : 'old'};
    log.push(mailbox[at]);
  }
}
function mailProblem(rule) {
  for (let length = 0; length <= 5; ++length) for (const letters of product(...Array(length).fill(['o', 'b'])))
    for (let limit = 0; limit <= 6; ++limit) {
      const mailbox = letters.join(''), needed = mailbox.lastIndexOf('o') + 1;
      const {log, rest, version} = upgrade(mailbox, limit, rule);
      if (log.join('') + rest !== mailbox) return 'lost or reordered mail';
      if (version === 'new' && rest.includes('o')) return 'unreadable mail reached the new version';
      if (version === 'new' && log.length !== needed) return 'switched too late';
      if ((version === 'new') !== (needed <= limit)) return 'wrong version at the limit';
    }
  return null;
}

test('old mail finishes on the old code, or the old version stays', () => {
  assert.equal(mailProblem(rules.mail), null);
  const broken = {
    'switches with old mail left': v => rules.mail(v) === STAY ? SWITCH : rules.mail(v),
    'one tick short': ([old, elapsed, limit]) => rules.mail([old, elapsed + 1, limit]),
    'limit beats an empty queue': v => v[1] >= v[2] ? STAY : rules.mail(v),
  };
  for (const [name, rule] of Object.entries(broken)) assert.notEqual(mailProblem(rule), null, name);
});
