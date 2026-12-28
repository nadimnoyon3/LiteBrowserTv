// Run: node tests/tv-navigation.test.cjs
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const code = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/tv.js'), 'utf8');
const results = [];
function navigate(name, key, positions, start, expected, modal = false) {
  let selected = start;
  const handlers = {};
  const nodes = positions.map((p, i) => ({
    tagName: p[2] || 'A', offsetWidth: 100, offsetHeight: 50,
    classList: { contains: () => false },
    getBoundingClientRect: () => ({left:p[0], top:p[1], width:100, height:50}),
    focus: () => { selected = i; }, scrollIntoView: () => {}
  }));
  const document = {activeElement:nodes[start], getElementById:()=>null, addEventListener:(n,f)=>{handlers[n]=f;},
    querySelector:()=>modal ? {querySelectorAll:()=>nodes.slice(1)} : null,
    querySelectorAll:()=>nodes};
  vm.runInNewContext(code, {document});
  handlers.keydown({key, preventDefault:()=>{}});
  assert.equal(selected, expected, name);
  results.push(name + ': PASS');
}
navigate('Right selects adjacent card', 'ArrowRight', [[0,0],[150,0],[0,100]],0,1);
navigate('Down selects next row', 'ArrowDown', [[0,0],[150,0],[0,100]],0,2);
navigate('Address editing keeps left arrow', 'ArrowLeft', [[0,0],[150,0,'INPUT']],1,1);
navigate('Weather dialog excludes background controls', 'ArrowUp', [[0,0],[0,100],[0,200]],1,1,true);
navigate('End of row remains focused', 'ArrowRight', [[0,0],[150,0]],1,1);
const handlers = {}, location = {href:''};
vm.runInNewContext(code, {location, document:{
  getElementById:()=>null,
  activeElement:{getAttribute:()=> 'https://example.com'},
  addEventListener:(n,f)=>{handlers[n]=f;}
}});
handlers.keydown({key:'Enter', repeat:true, preventDefault:()=>{}});
assert.equal(location.href, 'lite://home-options?u=https%3A%2F%2Fexample.com');
results.push('Hold OK opens shortcut options: PASS');

// Dictionary is overlaid at the right of the word field. Geometry alone cannot
// make Right from the switch return to that field, so exercise the reported flow.
{
  const events = {}, clicks = {};
  const doc = {activeElement:null, getElementById:id=>({q:word,dsw:dictionary}[id]||null),
    addEventListener:(n,f)=>{events[n]=f;}, querySelector:()=>null,
    querySelectorAll:()=>[word,dictionary]};
  function control(id, tagName, left, width) {
    return {id, tagName, value:'', selectionStart:0, selectionEnd:0,
      offsetWidth:width, offsetHeight:50, classList:{contains:()=>false},
      addEventListener:(n,f)=>{clicks[id+':'+n]=f;},
      getBoundingClientRect:()=>({left,top:0,width,height:50}),
      focus(){doc.activeElement=this;}, blur(){ if(clicks[id+':blur']) clicks[id+':blur'](); doc.activeElement=null; }, scrollIntoView(){}};
  }
  const word = control('q','INPUT',0,600), dictionary = control('dsw','BUTTON',500,100);
  vm.runInNewContext(code,{document:doc});
  doc.activeElement=dictionary;
  clicks['dsw:click']();
  assert.equal(doc.activeElement,word);
  results.push('Toggle dictionary focuses word field: PASS');
  function key(value) { events.keydown({...value,preventDefault(){}}); }
  key({key:'ArrowRight'});
  assert.equal(doc.activeElement,dictionary);
  results.push('Right leaves empty word field: PASS');
  key({key:'ArrowRight'});
  assert.equal(doc.activeElement,word);
  results.push('Right from dictionary switch returns to word field: PASS');
  doc.activeElement=dictionary; key({key:'ArrowLeft'});
  assert.equal(doc.activeElement,word);
  results.push('Left from dictionary switch returns to word field: PASS');
  assert.equal(word.readOnly,true);
  results.push('D-pad focus leaves address read-only: PASS');
  doc.activeElement=word; key({key:'Enter',repeat:false});
  assert.equal(word.readOnly,false); assert.equal(doc.activeElement,word);
  results.push('OK enables address editing: PASS');
  word.blur(); assert.equal(word.readOnly,true);
  results.push('Leaving address restores browse-only focus: PASS');
  clicks['q:click'](); assert.equal(word.readOnly,false);
  results.push('Explicit click enables editing: PASS');
  word.value='test'; word.selectionStart=word.selectionEnd=2;
  key({key:'ArrowRight'}); assert.equal(doc.activeElement,word);
  results.push('Arrow inside word keeps text editing: PASS');
  word.selectionStart=word.selectionEnd=4;
  key({keyCode:39}); assert.equal(doc.activeElement,dictionary);
  results.push('Legacy keyCode moves focus at text end: PASS');
}
console.log(results.join('\n'));
