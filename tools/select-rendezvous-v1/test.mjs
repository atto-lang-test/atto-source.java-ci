import {compileBody} from './emit.mjs';
import {readFileSync, writeFileSync, mkdtempSync, rmSync} from 'node:fs';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {spawnSync} from 'node:child_process';
import assert from 'node:assert/strict';

const [js, root] = process.argv.slice(2);
const methods = [], calls = [], expected = [];
for (const [suite,count,negative] of [['rendezvous-v1',24,0],['typed-v1',27,16]]) {
  const dir = join(root, suite);
  const rows = JSON.parse(readFileSync(join(dir,'cases.json')));
  assert.equal(rows.length,count);
  assert.equal(new Set(rows.map(r => r.name)).size,count);
  assert.equal(rows.filter(r => r.reject).length,negative);
  for (const r of rows) {
    assert.match(r.name,/^[a-z0-9-]+$/);
    const source = readFileSync(join(dir,r.name+'.atto'),'utf8');
    if (r.reject) {
      await assert.rejects(compileBody(js,source), e =>
        e.message.includes('E_LIVE_SELECT_PROFILE') && e.message.includes(r.reject));
      continue;
    }
    const name = 'guest' + methods.length;
    const body = await compileBody(js,source);
    methods.push('long '+name+'() {\n'+body+'\n}');
    calls.push('try { System.out.println(new Suite().'+name+'()); } ' +
      'catch (GuestError e) { System.out.println(e.getMessage()); }');
    expected.push(String(r.error ?? r.value));
  }
}
const lane = readFileSync(new URL('Lane.java',import.meta.url),'utf8');
const suite = `class Suite extends Lane {
  public static void main(String[] args) {
    ${calls.join('\n    ')}
  }
  ${methods.join('\n')}
}`;
const tmp = mkdtempSync(join(tmpdir(),'atto-jvm-'));
try {
  const file = join(tmp,'Suite.java');
  writeFileSync(file,lane.replace('// ENTRY_POINT',()=>suite));
  const r = spawnSync('java',['-XX:ActiveProcessorCount=1','-XX:TieredStopAtLevel=1',file],
    {encoding:'utf8',timeout:240000});
  if (r.error) throw r.error;
  assert.equal(r.status,0,r.stderr);
  assert.equal(r.stderr,'');
  assert.deepEqual(r.stdout,expected.join('\n')+'\n');
  console.log('PASS 35 JVM guest outcomes and 16 frontend rejections');
} finally { rmSync(tmp,{recursive:true,force:true}); }
