'use strict';
// Run real ZIP preview, recheck and apply in a separate synthetic profile.
module.exports=({root,st,arc,ix,fixture,write,preview,run,scalar,inline,extract})=>{
    const assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path');
    const prefix='data/group-check/',local=rel=>path.join(st,prefix,rel);
    const group='groups/Room.json',chat=id=>'group chats/'+id+'.jsonl';
    const phone={id:'Room',members:[],disabled_members:[],extension:{x:1,y:'two'},
        chats:['shared','shared-2','kept','phone-only','pc-active'],chat_id:'phone-active'};
    const pc={chat_id:'pc-active',chats:['phone-active','shared','shared-2','kept','pc-only'],members:[],id:'Room',
        extension:{y:'two',x:1},disabled_members:[]};
    const toZip=(meta,extra=[],ids=[...pc.chats,pc.chat_id])=>fixture([[group,JSON.stringify(meta)],...ids.map(id=>[chat(id),'PC '+id]),...extra]
        .map(([name,data])=>[prefix+name,data]));
    const expectReason=(res,reason,count)=>assert.ok(res.split('\n').includes('relation_reason\t'+reason+'\t'+count),reason+': '+res);
    const original=JSON.stringify(phone,null,2);
    write(local(group),original);write(local(chat('kept')),'phone content');toZip(pc);
    const baseline=preview();
    assert.equal(scalar(baseline,'add_count'),'2');assert.equal(scalar(baseline,'keep_count'),'5');
    assert.equal(scalar(baseline,'relationship_skipped'),'3');expectReason(baseline,'chat_not_registered',3);

    // A later edit to this definition or a new competing owner invalidates confirmation.
    const recheck=res=>run(['recheck',st,arc,ix,'',scalar(res,'archive_revision'),scalar(res,'installation_revision')],73);
    write(local(group),JSON.stringify({...phone,chats:['kept','phone-only']}));recheck(baseline);
    write(local(group),original);const restored=preview();
    write(local('groups/Late.json'),JSON.stringify({id:'Late',members:[],chats:['shared']}));recheck(restored);
    const ambiguous=preview();assert.equal(scalar(ambiguous,'add_count'),'0');expectReason(ambiguous,'owner_ambiguous',5);
    fs.unlinkSync(local('groups/Late.json'));

    for(const changed of [{...pc,extension:{x:2,y:'two'}},{...pc,disabled_members:['other.png']},
        {...pc,members:['new.png']}]){
        toZip(changed);const r=preview();assert.equal(scalar(r,'add_count'),'0');expectReason(r,'definition_changed',5);
    }
    // Differing legacy/implicit IDs do not gain the relaxed path. Nor does
    // unverifiable ZIP ownership when another definition cannot be parsed.
    const ancient={...phone};delete ancient.id;
    const ancientPc={...pc};delete ancientPc.id;
    write(local(group),JSON.stringify(ancient));toZip(ancientPc);expectReason(preview(),'definition_changed',5);
    write(local(group),original);toZip(pc,[['groups/Unclear.json','not-json']]);
    expectReason(preview(),'relationship_unverified',6);

    // A phone-only card is not evidence it is the group's PC character.
    const oneSided={...phone,members:['OnlyPhone.png']};
    write(local(group),JSON.stringify(oneSided));write(local('characters/OnlyPhone.png'),'phone');
    toZip({...pc,members:['OnlyPhone.png']});expectReason(preview(),'relationship_unverified',5);

    // Differing current pointers do not matter when both actual lists register
    // the chats. Byte-identical legacy groups retain their pointer/stem fallback.
    write(local(group),JSON.stringify({...phone,chat_id:'shared-2'}));toZip({...pc,chat_id:'shared'},[],['shared','shared-2']);
    assert.equal(scalar(preview(),'add_count'),'2');
    for(const [meta,id] of [[{members:[],chat_id:'legacy'},'legacy'],[{members:[]},'Room']]){
        write(local(group),JSON.stringify(meta));toZip(meta,[],[id]);assert.equal(scalar(preview(),'add_count'),'1');
    }

    write(local(group),original);toZip(pc);
    const fresh=preview(),stamp=scalar(fresh,'archive_revision'),target=scalar(fresh,'installation_revision');
    const box=path.join(root,'compatible-group'),work=path.join(box,'pc-merge-work-300'),pending=path.join(box,'pc-merge-pending');
    fs.mkdirSync(path.join(work,'files'),{recursive:true});fs.mkdirSync(path.join(work,'guard'));
    run(['plan',st,arc,ix,'',stamp,target,work,'9999999999']);
    inline(extract,['extract',arc,path.join(work,'files'),path.join(work,'selected.json')]);
    run(['prepare',st,work]);run(['recheck',st,arc,ix,'',stamp,target]);fs.renameSync(path.join(work,'guard'),pending);
    run(['apply',st,pending]);
    for(const id of ['shared','shared-2'])assert.equal(fs.readFileSync(local(chat(id)),'utf8'),'PC '+id);
    for(const id of ['pc-only','phone-only','pc-active','phone-active'])assert.ok(!fs.existsSync(local(chat(id))),id);
    assert.equal(fs.readFileSync(local(group),'utf8'),original);
    assert.equal(fs.readFileSync(local(chat('kept')),'utf8'),'phone content');
    console.log('PC group chat overlap: registered intersection only, metadata and existing files unchanged, reason counts and confirmation rechecks passed.');
};
