import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { stripTypeScriptTypes } from 'node:module';
const source = fs.readFileSync(new URL('../supabase/functions/_shared/driveClient.ts', import.meta.url),'utf8');
const proxy = fs.readFileSync(new URL('../supabase/functions/drive-proxy/index.ts', import.meta.url),'utf8');
const migration = fs.readFileSync(new URL('../supabase/migrations/202612200001_safe_reception_deletion.sql',import.meta.url),'utf8');
const body = source.slice(source.indexOf('export async function deletePrivateFileFromDrive'),source.indexOf('export async function getDriveStorageQuota')).replace('export async','async');
const compiled = stripTypeScriptTypes(body);
const meta = (extra={}) => ({id:'file-1',mimeType:'image/jpeg',parents:['folder-1'],ownedByMe:true,...extra});
function setup(responses) {
  const calls=[];
  const ctx = {getDriveAccessToken:async()=>'fake-test-token',DRIVE_API_BASE:'https://example.invalid',encodeURIComponent,
    fetch:async(url, opts)=>{calls.push({url,method:opts.method??'GET'});const out=responses.shift();if(!out)throw Error('Unexpected HTTP call');return out;}};
  vm.createContext(ctx);vm.runInContext(compiled+'\nthis.remove=deletePrivateFileFromDrive;',ctx);
  return {calls,remove:ctx.remove};
}
test('verified file can be deleted', async()=>{
  const {calls,remove}=setup([Response.json(meta()),new Response(null,{status:204})]);
  const result=await remove('file-1','folder-1');assert.equal(result.deleted,true);assert.equal(calls[1].method,'DELETE');
});
test('folders never deleted',async()=>{
 const {calls,remove}=setup([Response.json(meta({mimeType:'application/vnd.google-apps.folder'}))]);
 await assert.rejects(()=>remove('file-1','folder-1'));assert.equal(calls.length,1);
});
test('different parent never deleted',async()=>{
 const {calls,remove}=setup([Response.json(meta({parents:['wrong']}))]);
 await assert.rejects(()=>remove('file-1','folder-1'));assert.equal(calls.length,1);
});
test('not owned never deleted',async()=>{
 const {calls,remove}=setup([Response.json(meta({ownedByMe:false}))]);
 await assert.rejects(()=>remove('file-1','folder-1'));assert.equal(calls.length,1);
});
test('404 is not a confirmed deletion',async()=>{
 const {calls,remove}=setup([new Response(null,{status:404})]);
 assert.equal((await remove('file-1','folder-1')).deleted,false);assert.equal(calls.length,1);
});
test('failed delete stays unconfirmed',async()=>{
 const {remove}=setup([Response.json(meta()),new Response(null,{status:503})]);
 await assert.rejects(()=>remove('file-1','folder-1'),/503/);
});
test('proxy only deletes a claimed queue record',()=>{
 assert.match(proxy,/deletePrivateFileFromDrive\(job\.drive_file_id, job\.expected_parent_id\)/);
 assert.equal((proxy.match(/deletePrivateFileFromDrive\(/g)||[]).length,1);
 assert.match(proxy,/fn_claim_drive_deletions/);assert.match(proxy,/fn_finish_drive_deletion/);
 assert.match(proxy,/await requireStaffUser\(req\)/);
});
test('migration is non-destructive to catalog and denies public queue access (static)',()=>{
 assert.doesNotMatch(migration,/TRUNCATE TABLE|DROP INDEX|UPDATE public\.products/i);
 assert.match(migration,/REVOKE ALL ON TABLE public\.drive_delete_queue FROM PUBLIC, anon, authenticated/);
 assert.match(migration,/FOR UPDATE SKIP LOCKED/);
 assert.match(migration,/guard_queued_drive_reference/);
});
