package qa.runtime;

import java.util.*;
import static qa.protocol.Json.*;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import static java.nio.charset.StandardCharsets.UTF_8;

/** No session cookies. All private data uses the same authenticated API as the CLI. */
final class OperatorConsole {
    static void send(HttpExchange exchange,String path,String project) throws IOException {
        boolean script=path.equals("/console.js");
        byte[] body=(script?JS:PAGE).replace("$PROJECT",project).getBytes(UTF_8);
        var headers=exchange.getResponseHeaders();
        headers.set("Content-Type",(script?"text/javascript":"text/html")+"; charset=utf-8");
        headers.set("X-Content-Type-Options","nosniff");
        headers.set("Cache-Control","no-store");
        headers.set("Referrer-Policy","no-referrer");
        headers.set("Content-Security-Policy","default-src 'none'; script-src 'self'; connect-src 'self'; "+
                "style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
        exchange.sendResponseHeaders(200,body.length);
        exchange.getResponseBody().write(body);
    }
    static final String PAGE="""
        <!doctype html><html lang="ru"><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>Runtime V3 · $PROJECT</title>
        <style>
          *{box-sizing:border-box}body{margin:auto;padding:3vw;max-width:1100px;background:#f4f6f8;color:#182535;font:16px/1.5 system-ui}
          h1{font-size:1.8rem;margin-bottom:.35rem}h2{font-size:1.15rem;margin-top:0}
          section{background:white;margin:1rem 0;padding:1.2rem;border:1px solid #d7dee6;border-radius:.6rem}
          label{font-size:.9rem;display:block;flex:1}div{display:flex;gap:.75rem;align-items:end;flex-wrap:wrap}
          input,button{font:inherit;padding:.55rem .8rem;border-radius:.35rem;border:1px solid #95a6b8}
          input{width:100%;min-width:11rem}button{cursor:pointer;background:#164f63;color:white;border-color:transparent}
          button:hover{background:#126f71}li{margin:.65rem 0;overflow-wrap:anywhere}li button{margin:.3rem}
          pre{white-space:pre-wrap;overflow-wrap:anywhere;max-height:60vh;overflow:auto}output{color:#8a340c}
        </style>
        <h1>Runtime V3 · проект $PROJECT</h1>
        <section><div><label>Ключ оператора<input id="key" type="password" autocomplete="off"></label>
        <button id="refresh">Обновить</button><button id="clear">Выйти</button></div>
        <output id="status" role="status"></output></section>
        <main hidden>
        <section><h2>Новая заявка из Git</h2><div><label>Репозиторий<input id="repo" value="demo"></label>
        <label>Ссылка Git<input id="ref" value="refs/heads/main"></label>
        <label>Манифест<input id="file" value="orchestration/sprint.json"></label>
        <button id="stage">Проверить</button></div></section>
        <section><h2>Ожидают запуска</h2><ol id="queue"></ol></section>
        <section><h2>Спринты</h2><ol id="runs"></ol><pre id="details"></pre></section>
        <section><h2>Хранилище</h2><span id="volume"></span></section>
        </main><script src="/console.js"></script></html>
        """;
    static final String JS="""
        'use strict';
        const el=id=>document.getElementById(id), main=document.querySelector('main');
        let generation=0, request;
        function clearView(){
          generation++; main.hidden=true;
          for(const field of ['queue','runs','details','status','volume']) el(field).replaceChildren();
        }
        el('key').oninput=clearView;
        el('clear').onclick=()=>{el('key').value='';clearView()};
        window.addEventListener('pagehide',el('clear').onclick);
        async function api(path,body){
          const current=generation;
          const response=await fetch('/api/v1/projects/$PROJECT/'+path,{
            method:body?'POST':'GET', redirect:'error',credentials:'omit',
            headers:{Authorization:'Bearer '+el('key').value.trim(),'Content-Type':'application/json'},
            body:body?JSON.stringify(body):undefined
          });
          const json=await response.json();
          if(current!==generation) throw Error('Сессия изменена');
          if(!response.ok) throw Error(json.detail?.error||response.status);
          return json;
        }
        async function run(action){
          el('status').textContent='Запрос выполняется…';
          try {await action();el('status').textContent='';}
          catch(error){el('status').textContent=error.message;}
        }
        function list(id,rows,describe,label,action){
          el(id).replaceChildren();
          if(!rows.length)el(id).textContent='Пока пусто';
          for(const row of rows){
            const li=document.createElement('li'), button=document.createElement('button');
            li.textContent=describe(row);button.textContent=label;
            button.onclick=()=>run(()=>action(row));li.append(button);el(id).append(li);
          }
        }
        async function refresh(){
          const [queue,runs,v]=await Promise.all(['pending-sprints','sprints','storage'].map(p=>api(p)));
          main.hidden=false;
          list('queue',queue.sprints.filter(r=>r.status==='pending'),r=>[r.repository_id,r.ref,r.source_commit].join(' · '),
            'Запустить',async r=>{await api('pending-sprints/'+encodeURIComponent(r.id)+'/start',{});await refresh()});
          list('runs',runs.sprints,r=>[r.status,r.sprint_id].join(' · '),'Открыть',
            async r=>{el('details').textContent=JSON.stringify(await api('sprints/'+encodeURIComponent(r.sprint_id)),null,2)});
          el('volume').textContent=v.backend+' · '+v.artifacts+' артефактов · '+v.used_bytes+' из '+v.quota_bytes+' байт';
        }
        el('refresh').onclick=()=>run(refresh);
        el('stage').onclick=()=>run(async()=>{
          const body={repository_id:el('repo').value,ref:el('ref').value,manifest_path:el('file').value};
          const fingerprint=JSON.stringify(body);
          if(request?.fingerprint!==fingerprint)request={fingerprint,key:crypto.randomUUID()};
          await api('pending-sprints',{...body,idempotency_key:request.key});
          request=null;await refresh();
        });
        """;
}
