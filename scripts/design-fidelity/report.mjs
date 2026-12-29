const escape = value => String(value).replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
const image = bytes => "data:image/png;base64," + bytes.toString("base64");

export function htmlReport(result, reference, actual, diff) {
  const { environment: env, rate, differences, passed, title, note } = result;
  const rows = differences.map(({ target, property, expected, actual }) => {
    const kind = ["x", "y", "width", "height"].includes(property) ? "box" : property === "可见性" ? "missing" : "style";
    const delta = kind === "box" ? Number((actual - expected).toFixed(2)) : null;
    return `<tr data-kind="${kind}"><td>${escape(target)}</td><td>${escape(property)}</td>
      <td>${escape(expected)}</td><td>${escape(actual ?? "未采集")}</td>
      <td>${delta === null ? "—" : (delta > 0 ? "+" : "") + delta + " px"}</td></tr>`;
  });
  const images = [reference, actual, diff].map(image);
  return `<!doctype html>
<html lang="zh-CN"><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; script-src 'unsafe-inline'">
<title>${escape(title)} · 视觉对照</title>
<style>
*{box-sizing:border-box}body{background:#f4f5f7;color:#1b2332;margin:30px auto;padding:0 3vw;max-width:1860px;font:14px/1.6 system-ui,"Microsoft YaHei",sans-serif;font-variant-numeric:tabular-nums}
h1{font-size:25px;margin:0}h2{font-size:19px;margin:0}header,nav{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}
header{border-bottom:1px solid #d2d8e3;padding-bottom:16px}p{color:#4c586e;margin:6px 0 0}strong{color:${passed ? "#047253" : "#b42248"};font-size:17px}
nav{margin:22px 0 12px}button{background:white;border:1px solid #c6cdd8;color:inherit;border-radius:6px;padding:6px 13px;cursor:pointer;font:inherit}
button[aria-pressed=true]{background:#233652;color:white;border-color:#233652}
section{display:flex;gap:16px}figure{margin:0;flex:1;min-width:0}figcaption{font-weight:600;margin-bottom:6px}
img{display:block;width:100%;border:1px solid #d3d8df}#stack{position:relative}#stack img+img{position:absolute;inset:0;clip-path:inset(0 0 0 50%)}
#slider{width:100%;accent-color:#233652}table{border-collapse:collapse;width:100%;table-layout:fixed;background:white}
th,td{text-align:left;padding:9px 14px;overflow-wrap:anywhere;border-bottom:1px solid #e3e7ed}
th{background:#e6eaf0}th:first-child,th:nth-child(2){width:15%}th:last-child{width:10%}td:last-child{color:#b42248}
[hidden]{display:none!important}tr:hover{background:#f3f7fc}a{color:inherit}small{font-size:13px;color:#5c6a80}
</style>
<header><div><h1>${escape(title)}</h1><p>${env.width} × ${env.height} · ${escape(env.theme)} · ${escape(env.platform)} · ${escape(env.browser)} · DPR 1</p></div>
<div><strong>${passed ? "自动检查通过" : "存在偏差"}　像素差异 ${rate}　关键属性差异 ${rows.length} 项</strong>
<p>变化 ${result.changed} px · 限值 1% · 位置和尺寸误差 ≤ 2 px · 关键样式须一致</p></div></header>
${note ? "<p>" + escape(note) + "</p>" : ""}
<nav><div id="mode">
<button aria-pressed="true">并排对照</button> <button aria-pressed="false">叠加滑动</button> <button aria-pressed="false">差异图</button></div>
<small>差异图中，橙色仅相差一个色阶（占全图 ${(result.oneLevel * 100 / (env.width * env.height)).toFixed(2)}%），粉色为更大差异。两者都计入总数。</small></nav>
<main>
<section>${["参考设计", "当前实现"].map((text, index) => `<figure><figcaption>${text}</figcaption>
<a download="${index ? "actual" : "reference"}.png"><img alt="${text}" src="${images[index]}"></a></figure>`).join("")}</section>
<section hidden><figure><figcaption>左侧为参考设计，右侧为当前实现</figcaption><input id="slider" aria-label="分隔位置" type="range" value="50">
<div id="stack"></div></figure></section>
<section hidden><img alt="差异像素" src="${images[2]}"></section>
</main>
<nav><h2>关键元素</h2><div id="filter"><button aria-pressed="true">全部</button> <button aria-pressed="false">位置与尺寸</button> <button aria-pressed="false">样式</button> <button aria-pressed="false">缺失</button></div></nav>
<table><thead><tr><th>元素</th><th>属性</th><th>参考设计</th><th>当前实现</th><th>变化</th></tr></thead><tbody>${rows.join("")}</tbody></table>
<p id="count"></p>
<script>
for (const link of document.querySelectorAll("a[download]")) {
  const img=link.querySelector("img");
  link.href=img.src;
  document.querySelector("#stack").append(img.cloneNode());
}
function controls(selector, select){
  const buttons=document.querySelectorAll(selector+" button");
  buttons.forEach((b,i)=>b.onclick=()=>{
    buttons.forEach(x=>x.setAttribute("aria-pressed",String(x===b)));
    select(i);
  });
}
controls("#mode",i=>document.querySelectorAll("section").forEach((s,j)=>s.hidden=i!==j));
document.querySelector("#slider").oninput=e=>document.querySelector("#stack img+img").style.clipPath="inset(0 0 0 "+e.target.value+"%)";
function filter(i){
  const rows=[...document.querySelectorAll("tbody tr")];
  for(const row of rows)row.hidden=i!==0&&row.dataset.kind!==["","box","style","missing"][i];
  document.querySelector("#count").textContent="列出 "+rows.filter(r=>!r.hidden).length+" 项差异。自动检查完成后仍需复核视觉层次、素材和交互。";
}
controls("#filter",filter);
filter(0);
</script></html>`;
}
