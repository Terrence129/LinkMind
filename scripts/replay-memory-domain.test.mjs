import assert from 'node:assert/strict';
import test from 'node:test';
import {confirmsRepairOutcome,reportsMissingVendor,translatesClip} from './replay-memory-domain.mjs';

test('recognizes the observed wording and excludes an unsuccessful replacement trial',()=>{
    assert.ok(confirmsRepairOutcome('换完连续试印了二十张，一张都没再出现双线。'));
    assert.ok(confirmsRepairOutcome('更换青铜定位销后试印二十张。重影全部消失。'));
    assert.ok(confirmsRepairOutcome('连续试印二十张，重影（双线）全部消失。'));
    assert.equal(confirmsRepairOutcome('试印二十张，重影（双线）没有消失。'),false);
    assert.equal(confirmsRepairOutcome('换完连续试印了二十张，仍有双线。'),false);
    assert.equal(confirmsRepairOutcome('调低压力后没再出现双线。换青铜定位销后试印二十张，仍有双线。'),false);
});

test('recognizes that the document omits a store while rejecting a supplied store name',()=>{
    assert.ok(reportsMissingVendor('现有记录没写是哪家商店。'));
    assert.ok(reportsMissingVendor('只提到换上了定位销，没注明是从哪家店买的。'));
    assert.equal(reportsMissingVendor('替换件是在明河商店买的。'),false);
});

test('the translated implement is present as a noun',()=>{
    assert.ok(translatesClip('The blue ceramic clip left a crescent-shaped mark on the thin paper.'));
    assert.equal(translatesClip('Blue pottery clamped between thin paper leaves a crescent-shaped mark.'),false);
    assert.equal(translatesClip('Blue pottery pressed between thin sheets of paper leaves a crescent mark.'),false);
});
