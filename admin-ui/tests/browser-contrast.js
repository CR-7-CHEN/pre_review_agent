async page => {
 const results=await page.evaluate(()=>{
  const rgb=s=>(s.match(/[\d.]+/g)||[]).map(Number);
  const luminance=c=>c.slice(0,3).map(x=>x/255).map(x=>x<=.04045?x/12.92:((x+.055)/1.055)**2.4).reduce((a,v,i)=>a+v*[.2126,.7152,.0722][i],0);
  const ratio=(a,b)=>(Math.max(luminance(a),luminance(b))+.05)/(Math.min(luminance(a),luminance(b))+.05);
  const bg=el=>{
   const c=rgb(getComputedStyle(el).backgroundColor);
   return c.length===4&&c[3]===0&&el.parentElement?bg(el.parentElement):c;
  };
  const rows=[];
  for(const el of document.querySelectorAll('body *')){
   if(el.closest('svg')||!el.getClientRects().length||getComputedStyle(el).visibility==='hidden')continue;
   const direct=Array.from(el.childNodes).filter(n=>n.nodeType===Node.TEXT_NODE).map(n=>n.textContent).join('').trim();
   if(!direct)continue;
   const fg=rgb(getComputedStyle(el).color),background=bg(el);
   if(!background.length)continue;
   rows.push({text:direct.slice(0,30),contrast:Math.round(ratio(fg,background)*100)/100,fg:getComputedStyle(el).color,bg:background});
  }
  for(const el of document.querySelectorAll('input')){
   if(!el.getClientRects().length)continue;
   rows.push({text:'input '+el.id,contrast:Math.round(ratio(rgb(getComputedStyle(el).color),bg(el))*100)/100});
   if(el.placeholder)rows.push({text:'placeholder '+el.id,contrast:Math.round(ratio(rgb(getComputedStyle(el,'::placeholder').color),bg(el))*100)/100});
  }
  return rows;
 });
 const failures=results.filter(r=>r.contrast<4.5);
 if(failures.length)throw new Error(JSON.stringify(failures));
 return {result:'PASS rendered text >=4.5',checked:results.length,minimum:Math.min(...results.map(x=>x.contrast))};
}
