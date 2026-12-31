package com.hopdrop.app.core

import java.util.Locale

/** The page an iPhone (or any browser) sees. It is one file and needs no internet. */
object BrowserPage {
    fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format(Locale.US, "%.2f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", bytes / 1e6)
        bytes >= 1_000 -> "${bytes / 1_000} KB"
        else -> "$bytes bytes"
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    fun render(device: String, token: String, files: List<SharedFile>): String {
        val rows = files.joinToString("\n") { f ->
            val media = f.mime.startsWith("image/") || f.mime.startsWith("video/")
            val image = if (media) "<img src=\"/$token/t/${f.id}\" alt=\"\" loading=\"lazy\" onerror=\"this.remove()\">" else ""
            val open = if (media) "<a class=\"ghost\" href=\"/$token/f/${f.id}?view=1\" target=\"_blank\">Open</a>" else ""
            """<li><div class="thumb">$image</div><div class="info"><b>${esc(f.name)}</b><span>${formatSize(f.size)}</span></div>$open<a class="get" href="/$token/f/${f.id}" download>Save</a></li>"""
        }
        val downloads = if (files.isEmpty()) "" else """
<h2>Files for you</h2>
<ul>$rows</ul>
${if (files.size > 1) "<a class=\"all\" href=\"/$token/zip\">Save all ${files.size} as one ZIP (${formatSize(files.sumOf { it.size })})</a>" else ""}
<p class="tip"><b>To put a photo in the Photos app:</b> tap Open, then hold the picture and choose Save to Photos. Videos and saved files land in the Files app under Downloads. Open one there, tap Share, then Save Video or Save Image.</p>"""
        return """<!DOCTYPE html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Hopdrop</title><style>
:root{color-scheme:light dark;--bg:#f4f6f4;--card:#fff;--ink:#14211c;--dim:#5a6b63;--go:#0b6b4f;--on:#fff;--line:#dbe3de}
@media(prefers-color-scheme:dark){:root{--bg:#0f1613;--card:#19221e;--ink:#e6eeea;--dim:#9db0a7;--go:#5fd3ab;--on:#04231a;--line:#2a3630}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);font:17px/1.45 -apple-system,system-ui,sans-serif}
main{max-width:640px;margin:auto;padding:24px 16px 48px}h1{font-size:26px;margin:0 0 4px}h2{font-size:19px;margin:32px 0 10px}
p{margin:0;color:var(--dim)}ul{list-style:none;margin:0;padding:0;background:var(--card);border-radius:14px;overflow:hidden}
li{display:flex;align-items:center;gap:10px;padding:10px 12px;border-bottom:1px solid var(--line)}li:last-child{border:0}
.thumb{flex:none;width:48px;height:48px;border-radius:8px;background:var(--line);overflow:hidden}.thumb img{width:100%;height:100%;object-fit:cover}
.info{flex:1;min-width:0}.info b{display:block;font-weight:600;font-size:15px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.info span{color:var(--dim);font-size:14px}
a{text-decoration:none}.get,.ghost{flex:none;padding:12px 14px;border-radius:10px;font-size:15px;font-weight:600}.get{background:var(--go);color:var(--on)}.ghost{color:var(--go);padding:12px 4px}
.all,.pick{display:block;width:100%;text-align:center;margin-top:12px;padding:15px;border-radius:12px;background:var(--go);color:var(--on);font-weight:600}
.tip{font-size:15px;margin-top:12px}input[type=file]{position:absolute;opacity:0;width:1px;height:1px}input:focus-visible+.pick{outline:3px solid var(--ink);outline-offset:2px}
#sent{margin-top:12px}#sent:empty{display:none}progress{width:100%;accent-color:var(--go)}
</style></head><body><main><h1>Connected to ${esc(device)}</h1><p>Files move straight between the two phones. Nothing goes online.</p>
$downloads
<h2>Send to ${esc(device)}</h2>
<input id="pick" type="file" multiple><label class="pick" for="pick">Choose photos, videos or files</label>
<p class="tip"><b>For exact originals from an iPhone:</b> the photo picker may convert what you choose. In Photos, tap Share, then Save to Files first, and pick them here with Choose Files.</p>
<ul id="sent" aria-live="polite"></ul>
<script>
const pick=document.getElementById('pick'),list=document.getElementById('sent');let queue=Promise.resolve();
function send(file){return new Promise(done=>{const li=document.createElement('li'),box=document.createElement('div'),b=document.createElement('b'),s=document.createElement('span'),p=document.createElement('progress');
box.className='info';b.textContent=file.name;s.textContent='Waiting';p.max=1;p.value=0;box.append(b,p,s);li.append(box);list.append(li);
queue=queue.then(()=>new Promise(next=>{const x=new XMLHttpRequest();x.open('PUT','/$token/up?name='+encodeURIComponent(file.name));
x.setRequestHeader('Content-Type',file.type||'application/octet-stream');
x.upload.onprogress=e=>{p.value=e.loaded/(e.total||1);s.textContent=Math.round(100*p.value)+'%'};
x.onloadend=()=>{const ok=x.status===200;p.value=ok?1:0;s.textContent=ok?'Sent':'Failed. Check the Wi-Fi connection and choose it again.';next();done()};x.send(file)}))})}
pick.onchange=()=>{for(const f of pick.files)send(f);pick.value=''};
</script></main></body></html>"""
    }
}
