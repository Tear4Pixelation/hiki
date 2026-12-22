package io.hiki.core.publish

/**
 * The published site's only script (docs/publish.md §3.15): inline in every page, allowed by its SHA-256 in the CSP
 * (the server computes the hash from these exact characters). It only enhances: the search field gets instant results
 * from the site's `search-index.json` (the same index the script-free results page reads), and code blocks get a Copy
 * button. It never fetches page content, and removing it leaves every page's text unchanged.
 */
object SiteScript {
    val SOURCE: String = """
(function(){
var form=document.querySelector('form.site-search');
if(form){
var input=form.querySelector('input[name=q]');
var list=document.createElement('ul');list.className='search-results';list.hidden=true;list.setAttribute('role','listbox');
form.appendChild(list);
var index=null;
var base=form.getAttribute('action').replace(/search${'$'}/,'');
function load(){if(index)return Promise.resolve(index);return fetch(base+'search-index.json').then(function(r){return r.json();}).then(function(d){index=d;return d;});}
function show(q){
q=q.trim().toLowerCase();
while(list.firstChild)list.removeChild(list.firstChild);
if(!q){list.hidden=true;return;}
load().then(function(d){
var hits=d.filter(function(p){return p.t.toLowerCase().indexOf(q)>=0||p.x.toLowerCase().indexOf(q)>=0;}).slice(0,8);
while(list.firstChild)list.removeChild(list.firstChild);
hits.forEach(function(p){var li=document.createElement('li');var a=document.createElement('a');a.href=base+(p.s||'./');a.textContent=p.t;li.appendChild(a);list.appendChild(li);});
list.hidden=hits.length===0;
});
}
input.addEventListener('input',function(){show(input.value);});
input.addEventListener('keydown',function(e){if(e.key==='Escape'){list.hidden=true;}});
}
document.querySelectorAll('pre > code').forEach(function(code){
var button=document.createElement('button');button.type='button';button.className='copy';button.textContent='Copy';
button.addEventListener('click',function(){if(navigator.clipboard){navigator.clipboard.writeText(code.textContent).then(function(){button.textContent='Copied';setTimeout(function(){button.textContent='Copy';},1500);});}});
code.parentNode.appendChild(button);
});
})();
""".trim()
}
