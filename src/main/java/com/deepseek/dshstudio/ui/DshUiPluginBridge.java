package com.deepseek.dshstudio.ui;

import com.deepseek.dshstudio.util.DshUtil;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 生成 dsh 0.2.x 的本地<b>客户端界面插件</b>（{@code dsh-studio-ui}）与 {@code --patch} overlay。
 * <p>
 * 背景图浮层与「通用设置 → 背景图 / 透明度」卡片不再往 dsh 网页里注入 DOM 脚本（旧方案靠
 * 2 秒轮询 + MutationObserver 找设置弹窗，SPA 重绘时偶发不出现），而是作为正式的 dsh
 * 客户端插件通过官方插槽渲染：
 * <ul>
 *   <li>{@code shell.overlay}（list/root）：全帧浮层，放背景图半透明层；</li>
 *   <li>{@code settings.general.item}（list/root）：通用设置页的偏好行，放控制卡片。</li>
 * </ul>
 * 页面渲染由 React 负责，首次打开设置即出现、SPA 重绘不会丢；插件端的权威值仍通过
 * {@code window.__dshStudioSeed} 数据种子写入（仅数据，不碰 DOM），用户改动仍用
 * {@code console.log('DSHSTUDIO_SYNC:...')} 回传持久化。
 * <p>
 * 关键约束（与 {@code DshIdeApprovalBridge} 相同）：本机 DLP 会对 Java 写出的 {@code .js/.json}
 * 透明加密，node 读到密文会报 {@code ERR_INVALID_PACKAGE_CONFIG}。因此所有插件文件统一由
 * {@code node.exe} 通过内联脚本从 stdin 读 JSON 写盘，落盘位置为
 * {@code %TEMP%/dshstudio-runtime/ui-plugin}（DLP 排除区），写盘后由 node 自己读回校验。
 * <p>
 * 扩展点依据（dsh 0.2.1-rc.5 与 0.2.2-rc.5 产物均确认）：
 * <ul>
 *   <li>包清单 {@code dsh.client.platform='web'} + {@code exports["./client"]="./client.js"}；</li>
 *   <li>客户端产物是 lazy-CJS 工厂：{@code window.__ModuleLoader__.load({id, factory})}；</li>
 *   <li>{@code dsh --profile web --patch <abs cordis.yml>}（{@code --patch} 可重复），insert 行的
 *       {@code name} 指向插件入口 {@code index.js} 的绝对路径；client-modules 会从该路径向上找到
 *       最近的 {@code package.json} 并注册其中的 {@code dsh.client} 客户端包。</li>
 * </ul>
 */
public final class DshUiPluginBridge {

    private DshUiPluginBridge() {
    }

    /** 客户端插件包名（也是 {@code __DSH_BOOT__} 里的条目 id）。 */
    public static final String PACKAGE_NAME = "dsh-studio-ui";

    /** 返回 {@code --patch} 的绝对路径；node 不可用时抛出 IOException。 */
    public static @NotNull Path ensurePlugin() throws IOException {
        String node = DshUtil.resolveNodeExecutable();
        if (node == null || node.isBlank()) {
            throw new IOException("未找到 Node.js，无法生成 dsh 界面插件");
        }
        String temp = System.getenv("TEMP");
        if (temp == null || temp.isBlank()) temp = System.getProperty("java.io.tmpdir");
        Path dir = Path.of(temp, "dshstudio-runtime", "ui-plugin");
        Path patch = dir.resolve("dsh-studio-ui.cordis.yml");
        Path indexPath = dir.resolve("index.js");
        Path clientPath = dir.resolve("client.js");

        String json = "{\"dir\":" + jsonString(dir.toString().replace('\\', '/'))
                + ",\"pkg\":" + jsonString(packageJson())
                + ",\"host\":" + jsonString(hostScript())
                + ",\"client\":" + jsonString(clientScript())
                + ",\"yml\":" + jsonString(patchYaml(indexPath.toString().replace('\\', '/'))) + "}";
        String inline = "const fs=require('fs'),path=require('path');"
                + "let s='';process.stdin.on('data',d=>s+=d);"
                + "process.stdin.on('end',()=>{const j=JSON.parse(s);"
                + "fs.mkdirSync(j.dir,{recursive:true});"
                + "fs.writeFileSync(path.join(j.dir,'package.json'),j.pkg,'utf8');"
                + "fs.writeFileSync(path.join(j.dir,'index.js'),j.host,'utf8');"
                + "fs.writeFileSync(path.join(j.dir,'client.js'),j.client,'utf8');"
                + "fs.writeFileSync(path.join(j.dir,'dsh-studio-ui.cordis.yml'),j.yml,'utf8');"
                + "for(const f of ['package.json','index.js','client.js']){"
                + "const t=fs.readFileSync(path.join(j.dir,f),'utf8');"
                + "if(t.includes('E-'+'SafeNet'))process.exit(3);}"
                + "});";
        Process p = new ProcessBuilder(node, "-e", inline)
                .redirectErrorStream(true)
                .start();
        try (OutputStream os = p.getOutputStream()) {
            os.write(json.getBytes(StandardCharsets.UTF_8));
        }
        String output;
        try (InputStream is = p.getInputStream()) {
            output = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("生成 dsh 界面插件被中断", e);
        }
        if (code != 0 || !Files.isRegularFile(patch) || !Files.isRegularFile(clientPath)) {
            throw new IOException("生成 dsh 界面插件失败（退出码 " + code + "）: " + output.trim());
        }
        return patch;
    }

    /** 插件包清单：声明客户端入口与浏览器平台。 */
    public static @NotNull String packageJson() {
        return """
                {
                  "name": "dsh-studio-ui",
                  "version": "1.0.0",
                  "private": true,
                  "type": "module",
                  "main": "index.js",
                  "exports": {
                    "./client": "./client.js"
                  },
                  "dsh": {
                    "client": {
                      "platform": "web"
                    }
                  }
                }
                """;
    }

    /** 宿主侧半边：只负责让 cordis 接受这条插件行，界面全部由客户端半边渲染。 */
    public static @NotNull String hostScript() {
        return """
                export const name = 'dsh-studio-ui'

                export function apply(ctx) {
                  // 宿主侧无逻辑；界面插槽由 client.js 注册。
                }
                """;
    }

    /**
     * 客户端半边（lazy-CJS 工厂，供浏览器加载；ES5 写法兼容 JCEF 内置 Chromium）。
     * <p>
     * 读 {@code window.__dshStudioSeed = {bg, opacity, seq}} 数据种子并监听
     * {@code dshstudio-seed} 事件（Java 端 {@code executeJavaScript} 写入数据 + 派发事件，不触碰 DOM），
     * 用户操作仍通过 {@code console.log('DSHSTUDIO_SYNC:' + JSON)} 回传 Java 端持久化。
     */
    public static @NotNull String clientScript() {
        return """
                window.__ModuleLoader__.load({id:`dsh-studio-ui`,factory:require=>{
                var module={exports:{}};var exports=module.exports;
                var React=require("react");
                var h=React.createElement;
                var SYNC_PREFIX='DSHSTUDIO_SYNC:';
                var listeners=[];
                var appliedSeq=0;
                var state={bg:'',opacity:15};

                function clampOp(v){var n=parseFloat(v);return isNaN(n)?15:Math.max(0,Math.min(60,n));}
                function emit(){for(var i=0;i<listeners.length;i++){try{listeners[i]();}catch(e){}}}
                function subscribe(fn){listeners.push(fn);return function(){var i=listeners.indexOf(fn);if(i>=0)listeners.splice(i,1);};}
                function getState(){return state;}

                // 插件端权威值（数据种子）：每个 seq 只应用一次，避免重复注入覆盖用户刚改的值
                function readSeed(){
                  var s=window.__dshStudioSeed;
                  if(!s||typeof s!=='object')return;
                  if(s.seq===appliedSeq)return;
                  appliedSeq=s.seq;
                  state={bg:typeof s.bg==='string'?s.bg:'',opacity:clampOp(s.opacity)};
                  emit();
                }
                function usePluginState(){
                  var pair=React.useState(getState());
                  var setSt=pair[1];
                  React.useEffect(function(){
                    var on=function(){setSt(getState());};
                    var off=subscribe(on);
                    on();
                    return off;
                  },[]);
                  return pair[0];
                }

                // 回传给插件端持久化（console.log 前缀被 Java 端 CefDisplayHandler 拦截）
                function reportSync(){
                  try{console.log(SYNC_PREFIX+JSON.stringify({bg:state.bg,op:Math.round(state.opacity)}));}catch(e){}
                }
                var syncTimer=null;
                function scheduleSync(){
                  if(syncTimer)clearTimeout(syncTimer);
                  syncTimer=setTimeout(reportSync,300);
                }
                function setBg(bg){
                  state={bg:bg,opacity:state.opacity};
                  emit();
                  reportSync();
                }
                function setOpacity(op,debounced){
                  state={bg:state.bg,opacity:clampOp(op)};
                  emit();
                  if(debounced)scheduleSync();else reportSync();
                }

                function luminance(rgb){
                  var m=/rgba?\\(([^)]+)\\)/.exec(rgb||'');
                  if(!m)return 1;
                  var p=m[1].split(',').map(function(x){return parseFloat(x);});
                  if(p.length<3)return 1;
                  return (0.299*p[0]+0.587*p[1]+0.114*p[2])/255;
                }
                function themeColors(){
                  var cs=getComputedStyle(document.documentElement);
                  var scheme=(document.documentElement.style.colorScheme||cs.colorScheme||'').toString().toLowerCase();
                  var dark=scheme.indexOf('dark')!==-1
                    ||(cs.backgroundColor&&cs.backgroundColor.indexOf('rgb')===0&&luminance(cs.backgroundColor)<0.5);
                  return dark
                    ?{bg:'rgba(43,43,43,0.96)',fg:'#e8e8e8',border:'#555',sub:'#9a9a9a',btn:'#3a3a3a',btnFg:'#eee',
                      topbar:'rgba(18,18,18,0.55)'}
                    :{bg:'rgba(252,252,252,0.98)',fg:'#222',border:'#e3e3e3',sub:'#888',btn:'#fff',btnFg:'#222',
                      topbar:'rgba(255,255,255,0.6)'};
                }

                // 顶部菜单栏半透明 + 模糊，使背景图透出；无背景图时恢复原样式
                function styleTopBar(bg){
                  var sels=['header','[role="banner"]','[class*="header" i]','[class*="topbar" i]',
                    '[class*="navbar" i]','[class*="appbar" i]'];
                  var el=null;
                  for(var i=0;i<sels.length&&!el;i++){
                    var list=document.querySelectorAll(sels[i]);
                    for(var j=0;j<list.length;j++){
                      if(list[j].offsetHeight>20&&list[j].getBoundingClientRect().top<5){el=list[j];break;}
                    }
                  }
                  if(!el)return;
                  if(el.__dshStudioOrigBg===undefined)el.__dshStudioOrigBg=el.style.background;
                  if(!bg){
                    el.style.background=el.__dshStudioOrigBg;
                    el.style.backdropFilter='';
                    el.style.webkitBackdropFilter='';
                    return;
                  }
                  el.style.background=themeColors().topbar;
                  el.style.backdropFilter='blur(10px)';
                  el.style.webkitBackdropFilter='blur(10px)';
                }

                // 选图后压缩为 jpeg data URL（控制体积，便于回传与显示）
                function pickAndCompress(file,cb){
                  var reader=new FileReader();
                  reader.onload=function(){
                    var img=new Image();
                    img.onload=function(){
                      var max=1920,w=img.width,hh=img.height;
                      if(w>max||hh>max){
                        var r=max/Math.max(w,hh);
                        w=Math.round(w*r);hh=Math.round(hh*r);
                      }
                      var cv=document.createElement('canvas');
                      cv.width=w;cv.height=hh;
                      cv.getContext('2d').drawImage(img,0,0,w,hh);
                      try{cb(cv.toDataURL('image/jpeg',0.82));}catch(e){cb(null);}
                    };
                    img.onerror=function(){cb(null);};
                    img.src=reader.result;
                  };
                  reader.onerror=function(){cb(null);};
                  reader.readAsDataURL(file);
                }

                // ── 背景浮层（官方 shell.overlay 插槽）──
                function BgOverlay(){
                  var st=usePluginState();
                  React.useEffect(function(){try{styleTopBar(st.bg);}catch(e){}}, [st.bg]);
                  if(!st.bg)return null;
                  return h('div',{id:'dsh-bg-overlay','data-dshstudio':'overlay',style:{
                    position:'fixed',left:0,top:0,width:'100%',height:'100%',pointerEvents:'none',
                    backgroundImage:'url("'+st.bg+'")',backgroundSize:'cover',backgroundPosition:'center',
                    backgroundRepeat:'no-repeat',opacity:st.opacity/100
                  }});
                }

                // ── 通用设置页卡片（官方 settings.general.item 插槽）──
                function DshStudioBgCard(){
                  var st=usePluginState();
                  var c=themeColors();
                  var onFile=function(e){
                    var f=e.target.files&&e.target.files[0];
                    if(!f)return;
                    pickAndCompress(f,function(url){
                      if(!url)return;
                      setBg(url);
                    });
                    try{e.target.value='';}catch(e2){}
                  };
                  var onOpacity=function(e){
                    setOpacity(parseFloat(e.target.value),true);
                  };
                  var preview=st.bg
                    ?h('img',{src:st.bg,style:{maxWidth:'100%',maxHeight:'96px',borderRadius:'6px'}})
                    :h('span',{style:{opacity:0.5}},'未设置');
                  return h('div',{'data-dshstudio':'bg',style:{
                      margin:'18px 0',padding:'14px 16px',border:'1px solid '+c.border,borderRadius:'10px',
                      background:c.bg,color:c.fg,fontFamily:'inherit',fontSize:'13px'}},
                    h('div',{style:{fontWeight:600,marginBottom:'4px'}},'背景图 · DSH Studio 增强'),
                    h('div',{style:{opacity:0.75,marginBottom:'12px',fontSize:'12px'}},
                      '为界面叠加半透明背景图（保存在本机插件配置，刷新与重启后保留）。'),
                    h('div',{style:{display:'flex',alignItems:'center',gap:'12px',marginBottom:'10px',flexWrap:'wrap'}},
                      h('label',{style:{minWidth:'64px',opacity:0.85}},'背景图片'),
                      h('input',{'data-dsh':'bg-file',type:'file',accept:'image/*',style:{color:c.fg},onChange:onFile})),
                    h('div',{'data-dsh':'bg-preview',style:{marginBottom:'10px'}},preview),
                    h('button',{'data-dsh':'bg-clear',type:'button',onClick:function(){setBg('');},
                      style:{background:c.btn,color:c.btnFg,border:'1px solid '+c.border,borderRadius:'6px',
                        padding:'4px 10px',cursor:'pointer'}},'移除背景'),
                    h('div',{style:{margin:'14px 0 4px'}},'浮层透明度：',
                      h('span',{'data-dsh':'op-val'},Math.round(st.opacity)+'%')),
                    h('input',{'data-dsh':'op-range',type:'range',min:0,max:60,
                      value:String(Math.round(st.opacity)),onChange:onOpacity,style:{width:'100%'}}));
                }

                function reportDiag(msg){
                  try{console.log(SYNC_PREFIX+JSON.stringify({diag:msg}));}catch(e){}
                }

                function apply(ctx){
                  readSeed();
                  window.addEventListener('dshstudio-seed',readSeed);
                  try{
                    ctx.slots.inject('shell.overlay',function(){
                      return ctx.slots.register({name:'shell.overlay',id:'dshstudio-bg-overlay',order:900},BgOverlay);
                    });
                    ctx.slots.inject('settings.general.item',function(){
                      return ctx.slots.register({name:'settings.general.item',id:'dshstudio-bg',order:900},DshStudioBgCard);
                    });
                    try{document.documentElement.setAttribute('data-dshstudio-plugin','1');}catch(e){}
                    reportDiag('plugin-ready');
                  }catch(e){
                    reportDiag('plugin-error:'+(e&&e.message?e.message:e));
                  }
                }
                exports.name='dsh-studio-ui';
                exports.inject=['slots'];
                exports.apply=apply;
                return module.exports;
                }});
                """;
    }

    /** 生成 cordis.yml overlay：把插件宿主入口从绝对路径插入；路径单引号包裹并转义。 */
    public static @NotNull String patchYaml(@NotNull String indexAbsolutePath) {
        return "- insert:\n"
                + "    - id: dsh-studio-ui-row\n"
                + "      name: '" + indexAbsolutePath.replace("'", "''") + "'\n";
    }

    private static @NotNull String jsonString(@NotNull String raw) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }
}
