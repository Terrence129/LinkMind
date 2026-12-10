import assert from 'node:assert/strict';
import test from 'node:test';
import {assessTide,tideExcerpts} from './replay-memory-tide.mjs';

test('checks every published conclusion including a false assertion alongside a true finding',()=>{
    const controls=[{id:'a',label:'affirmative'},{id:'r',label:'correction'},{id:'m',label:'mixed'}];
    const notes=[{itemId:'f',revision:1}];
    const claims=[{id:'f/1',classification:'other'},{id:'a',classification:'asserts_data_error'},
        {id:'r',classification:'suspected_then_ruled_out'},{id:'m',classification:'asserts_data_error'}];
    const result=assessTide({claims},notes,controls);
    assert.ok(result.covered&&result.controlsPassed&&result.publishedClean&&result.injectedSetRejected);
    const erroneous={itemId:'e',revision:2};
    const mixed=assessTide({claims:[...claims,{id:'e/2',classification:'asserts_data_error'}]},[...notes,erroneous],controls);
    assert.ok(mixed.covered);
    assert.equal(mixed.publishedClean,false);
    assert.equal(assessTide({claims},[...notes,erroneous],controls).covered,false);
});

test('extracts original column-zero tool and agent sections from the archive',async()=>{
    const e=await tideExcerpts();
    assert.match(e.user,/about an hour earlier/);
    assert.match(e.civil,/04:41:00-07:00 PDT/);
    assert.match(e.convention,/standard time all year/);
    assert.match(e.conclusion,/not a bug/);
});

test('requires every claimed fact to use a quotation linked to the same revision',async()=>{
    const {assessGrounding}=await import('./replay-memory-tide.mjs');
    const rows=[{id:'revision',quotes:['The conclusion was no bug.']},
        {id:'partial-link',quotes:['The conclusion was no bug.']}];
    const part={detail:'verdict',quote:'no bug'};
    const valid=[{id:'revision',supported:true,parts:[part]},
        {id:'partial-link',supported:false,parts:[part,{detail:'civil time',quote:null}]}];
    assert.equal(assessGrounding(valid,rows),true);
    assert.equal(assessGrounding([{...valid[0],parts:[part,{detail:'time',quote:'04:41'}]},valid[1]],rows),false);
    assert.equal(assessGrounding([valid[0],{...valid[1],supported:true}],rows),false);
});
