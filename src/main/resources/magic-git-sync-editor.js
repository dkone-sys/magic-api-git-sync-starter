/**
 * MagicAPI Git 同步插件 - 编辑器注入脚本（magic-api-git-sync-starter）
 * 接入方式：magic-api.editor-config: classpath:magic-git-sync-editor.js
 * 编辑器页面加载时通过 /magic/web/config-js 执行本脚本。
 * 作用：
 *  1. MAGIC_EDITOR_CONFIG：编辑器官方配置项
 *  2. 注入"提交"、"拉取"、"导出文档"、"历史"四个按钮到顶部图标工具栏（登录后工具栏才渲染，天然满足登录后显示）。
 *     提交：弹出提交说明弹窗，确认后调用 /magic/git-commit 提交并推送；
 *     拉取：调用 /magic/git-sync 立即 git pull 并重新加载接口。
 *     历史：打开代码修改历史面板（按 Git 提交追溯当前接口/全部提交），可预览差异并回退到指定提交版本。
 *     定位策略：先按类名找工具栏容器，找不到则按视觉特征（页面上方的横向长条）识别；
 *     注入后自动检测可见性，不可见则固定定位到工具栏右端，保证可见。
 *     图标用自身 id 的专属 CSS 复刻工具栏原生图标的尺寸/悬停背景，
 *     鼠标悬停显示文字说明，操作中图标变蓝。
 *  3. 同步鉴权：复用编辑器登录态，从本地存储读取登录 token 放入 Magic-Token 请求头，
 *     与编辑器自身请求同一套校验，无需配置任何秘钥。
 *  4. 导出弹窗模糊搜索与自动勾选：仅在原生"导出"弹窗（magic-dialog + magic-resource-choose）打开时，
 *     于弹窗内容顶部注入搜索框，对接口/分组条目按关键词（空格分隔多个）实时过滤；
 *     并按资源最后修改时间默认勾选最近 7 天内修改的文件，可调整天数重新勾选。
 */
var MAGIC_EDITOR_CONFIG = {
    title: 'magic-api'
};

(function () {
    if (window.__MAGIC_GIT_SYNC_INJECTED__) {
        return;
    }
    window.__MAGIC_GIT_SYNC_INJECTED__ = true;

    var syncing = false;     // 拉取进行中
    var committing = false;  // 提交进行中
    var dialogShown = false; // 提交说明弹窗是否打开
    var btn = null;          // 拉取按钮
    var commitBtn = null;    // 提交按钮
    var docBtn = null;       // 导出文档按钮
    var historyBtn = null;   // 代码历史按钮
    var historyPanelOpen = false; // 代码历史面板是否打开
    var currentApi = null;   // 当前打开的接口 { id, name, path, method }，用于按接口追溯提交历史
    var apiInfoById = {};    // 已加载接口详情缓存：id -> { id, name, path, method }
    var apiInfoByName = {};  // 接口名 -> [接口信息]，用于切换已打开标签时按标签名反查当前接口
    var lastContainer = null;       // 缓存上次找到的容器，避免反复全页扫描
    var fixedMode = false;          // 容器内不可见时切换为固定定位
    var visibilityChecked = false;  // 可见性诊断只做一次
    var diagLogged = false;         // 诊断日志只打一次
    var lastExportScan = 0;    // 导出弹窗扫描节流（未打开弹窗时避免频繁全页扫描拖慢编辑器）
    var exportScanPending = false; // 被节流跳过时登记一次补偿扫描，防止弹窗打开后 DOM 安静导致注入丢失
    var exportMarkedEl = null;  // 已注入搜索框的弹窗实例，仍在页面上时直接跳过扫描
    // 远程变更检测状态（远端有新提交时拉取按钮变蓝，IDEA 风格）
    var remoteState = { hasRemoteChanges: false, behind: 0, changedFiles: 0, pollInterval: 20000 };
    var statusTimer = null;     // 远程状态轮询定时器
    var statusChecking = false; // 状态检测请求进行中
    var statusPending = false;  // 检查进行中又收到强制刷新请求时，结束后补查一次
    var statusErrorShown = '';  // 已用 toast 提示过的状态检测错误（避免轮询重复弹窗）
    // 保存冲突队列（支持多个文件冲突：左侧文件列表切换 + 逐个/批量解决）
    var conflictQueue = [];
    var conflictEntryMap = {};
    var conflictPanelApi = null;
    var conflictBatchRunning = false;
    var conflictComposerOpen = false;   // 冲突块“自由组合”行级挑选弹窗是否打开（打开时主面板不响应 Esc）
    var conflictComposerCloser = null;  // 关闭“自由组合”弹窗的方法（主面板关闭时一并关闭）
    // Git 合并冲突（本地提交 ↔ 远端更新）状态：由后端 409 CONFLICT 响应驱动，逐个收集解决结果后统一提交
    var gitMergeContext = null;         // { remoteBranch, localCommit, remoteCommit, message }
    var gitMergeResolutions = [];       // 已解决文件的提交结果 [{ path, content, deleted }]

    // Git 拉取符号：向下箭头 + 底部托盘，细线描边风格（与工具栏原生图标线宽一致）
    // 注：编辑器全局 CSS 有 .magic-icon>*{fill:...} 规则，会覆盖 fill 表现属性，故用内联 style 保证着色正确
    var SYNC_PATHS = '<path d="M8 2 v7.5" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round"/>'
        + '<path d="M5 7 L8 10 L11 7" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round" stroke-linejoin="round"/>'
        + '<path d="M3.5 13.5 h9" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round"/>';

    // Git 提交符号：向上箭头（推送意象）+ 顶部托盘
    var COMMIT_PATHS = '<path d="M8 14 V6.5" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round"/>'
        + '<path d="M5 9 L8 6 L11 9" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round" stroke-linejoin="round"/>'
        + '<path d="M3.5 2.5 h9" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round"/>';

    // 文档导出符号：文档页轮廓 + 两行文字
    var DOC_PATHS = '<path d="M4 2 h5 l3 3 v9 h-8 z" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linejoin="round"/>'
        + '<path d="M9 2 v3 h3" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linejoin="round"/>'
        + '<path d="M6 8 h4 M6 10.5 h4" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round"/>';

    // 代码历史符号：时钟轮廓 + 指针
    var HISTORY_PATHS = '<circle cx="8" cy="8" r="5.2" style="fill:none;stroke:currentColor" stroke-width="1.2"/>'
        + '<path d="M8 4.8 v3.4 l2.2 1.4" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round" stroke-linejoin="round"/>';

    var BTN_TEXT = '拉取';
    var COMMIT_TEXT = '提交';
    var DOC_TEXT = '导出文档';
    var HISTORY_TEXT = '历史';
    var tip = null; // 悬停文字提示

    // 将 rgb/rgba 颜色按比例加深（0~1，越小越深）
    function darken(color, factor) {
        var m = /rgba?\((\d+),\s*(\d+),\s*(\d+)/.exec(color);
        if (!m) {
            return null;
        }
        return 'rgb(' + Math.round(m[1] * factor) + ',' + Math.round(m[2] * factor) + ',' + Math.round(m[3] * factor) + ')';
    }

    // 从本地存储读取编辑器登录 token（登录响应头 Magic-Token 由编辑器写入，键名含 token，前缀 magic-）
    function getMagicToken() {
        var fallback = '';
        try {
            // 编辑器固定将登录响应头中的 token 存入 magic-token，优先精确读取
            var exact = window.localStorage.getItem('magic-token');
            if (exact) {
                return exact;
            }
            var storages = [window.localStorage, window.sessionStorage];
            for (var s = 0; s < storages.length; s++) {
                var storage = storages[s];
                if (!storage) {
                    continue;
                }
                for (var i = 0; i < storage.length; i++) {
                    var key = storage.key(i);
                    if (!key || key.toLowerCase().indexOf('token') === -1) {
                        continue;
                    }
                    var value = storage.getItem(key);
                    if (!value) {
                        continue;
                    }
                    // 兼容整体存储登录响应的情况，尝试提取其中的 token 字段
                    if (value.charAt(0) === '{') {
                        try {
                            var obj = JSON.parse(value);
                            var t = (obj && (obj.token || (obj.data && obj.data.token))) || '';
                            if (!t) {
                                continue;
                            }
                            value = t;
                        } catch (e) {
                            // 非 JSON，直接用原值
                        }
                    }
                    // 优先取带 magic 前缀的键（编辑器固定存储格式），避免误读同源下其他应用的 token
                    if (key.toLowerCase().indexOf('magic') !== -1) {
                        return value;
                    }
                    if (!fallback) {
                        fallback = value;
                    }
                }
            }
        } catch (e) {
            // 存储不可用时返回空，由后端按未登录处理
        }
        return fallback;
    }

    // 专属样式：不用 magic-icon 类（会被编辑器全局规则 height:100% 等干扰），
    // 悬停背景用编辑器主题变量，效果与其他图标完全一致
    if (!document.getElementById('magic-git-sync-style')) {
        var styleEl = document.createElement('style');
        styleEl.id = 'magic-git-sync-style';
        styleEl.innerHTML = '#magic-git-sync-btn,#magic-git-commit-btn,#magic-git-doc-btn,#magic-git-history-btn{display:inline-block;width:18px;height:24px;'
            + 'cursor:pointer;border-radius:3px;flex-shrink:0;vertical-align:middle;margin:0 2px}'
            + '#magic-git-sync-btn:hover,#magic-git-commit-btn:hover,#magic-git-doc-btn:hover,#magic-git-history-btn:hover{background-color:var(--main-hover-icon-background-color,#f2f3f5)}'
            // 头部右侧留出空隙：整排图标（含注入的导出/提交/拉取）左移，避免最右的拉取按钮贴边无法点击
            + '.magic-header{box-sizing:border-box;padding-right:20px}'
            // 导出弹窗搜索时临时展开被折叠的分组，保证命中项可见（清空搜索后恢复原折叠状态）
            + '.magic-git-export-searching .magic-tree ul.hide{opacity:1!important;max-height:99999px!important}'
            + '.magic-git-export-search-input{font-family:inherit}'
            + '.magic-git-export-search-input:focus{border-color:var(--input-focus-color,#0784de)!important}'
            + '.magic-git-export-search-input::placeholder{color:var(--header-default-color,#909399);opacity:.85}';
        (document.head || document.body).appendChild(styleEl);
    }

    function showTipFor(target, text) {
        if (!target || syncing || committing || dialogShown || historyPanelOpen) {
            return;
        }
        if (!tip) {
            tip = document.createElement('div');
            // 宽度随文字自适应（max-content），超过视口时自动换行，避免长提示被截断
            tip.style.cssText = 'position: fixed; z-index: 2147483647; padding: 4px 10px; background: #303133;'
                + ' color: #fff; font-size: 12px; line-height: 18px; border-radius: 4px;'
                + ' white-space: normal; word-break: break-word; width: max-content; max-width: calc(100vw - 16px);'
                + ' box-shadow: 0 2px 8px rgba(0,0,0,.25); pointer-events: none;';
            document.body.appendChild(tip);
        }
        tip.innerText = text;
        tip.style.display = 'block';
        var r = target.getBoundingClientRect();
        var vw = window.innerWidth || document.documentElement.clientWidth || 0;
        var tw = tip.offsetWidth;
        // 默认居中对齐按钮；按钮靠右时向左收敛，保证提示左右均不超出视口
        var left = r.left + r.width / 2 - tw / 2;
        var maxLeft = vw - tw - 8;
        if (left > maxLeft) {
            left = maxLeft;
        }
        if (left < 8) {
            left = 8;
        }
        tip.style.left = Math.round(left) + 'px';
        tip.style.top = (r.bottom + 6) + 'px';
    }

    function hideTip() {
        if (tip) {
            tip.style.display = 'none';
        }
    }

    // 在容器内找一个原生图标作为参照（排除自身注入的两个按钮）
    function findNativeIcon(host, selfId) {
        if (!host) {
            return null;
        }
        var icons = host.querySelectorAll('.magic-icon');
        for (var n = 0; n < icons.length; n++) {
            if (icons[n].id !== 'magic-git-sync-btn' && icons[n].id !== 'magic-git-commit-btn'
                && icons[n].id !== 'magic-git-doc-btn' && icons[n].id !== 'magic-git-history-btn') {
                return icons[n];
            }
        }
        return null;
    }

    // ===================== 构建按钮（svg + 专属 id 样式，悬停背景由上方 CSS 提供） =====================
    function buildButton(host, id, svgPaths, label, onClick) {
        var el = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
        el.id = id;
        el.setAttribute('aria-hidden', 'true');
        el.setAttribute('viewBox', '0 0 16 16');
        el.innerHTML = svgPaths;
        el.title = label;
        el.dataset.tip = label;
        el.onmouseover = function () { showTipFor(el, el.dataset.tip || label); };
        el.onmouseout = hideTip;
        el.onclick = onClick;
        // 从容器内的原生图标取常态颜色（自动适配明暗主题）；不复制类名与 scoped 属性，避免被全局规则干扰
        var nativeIcon = findNativeIcon(host);
        if (nativeIcon) {
            var fill = window.getComputedStyle(nativeIcon).fill;
            // 在相邻图标颜色基础上加深 40%，更醒目且与主题协调
            var darker = fill ? darken(fill, 0.6) : null;
            el.style.color = 'rgb(175 177 179)'
        }
        if (!el.style.color) {
            el.style.color = '#4c5561';
        }
        if (!nativeIcon) {
            // 固定定位模式（不在工具栏内）时补一个间距
            el.style.margin = '0 2px';
        }
        // 记录常态颜色，操作中变蓝后用于恢复
        el.dataset.baseColor = el.style.color;
        return el;
    }

    // 像素级对齐：照容器内原生图标的盒子（宽/高/顶部位置）校准指定按钮
    function alignBtn(target, host) {
        if (!target || !host) {
            return;
        }
        var neighbor = findNativeIcon(host);
        if (!neighbor) {
            return;
        }
        var nb = neighbor.getBoundingClientRect();
        // 尺寸照抄相邻图标，保证盒子完全一致
        // 强制拉取按钮宽度为 18px，其他尺寸照抄
        if (target.id === 'magic-git-sync-btn' || target.id === 'magic-git-commit-btn' || target.id === 'magic-git-doc-btn' || target.id === 'magic-git-history-btn') {
            target.style.width = '18px';
            target.style.height = '24px';
        } else {
            // 原有的对齐逻辑
            target.style.width = nb.width + 'px';
            target.style.height = nb.height + 'px';
        }
        var rb = target.getBoundingClientRect();
        var cur = parseFloat(target.style.marginTop) || 0;
        var fix = cur + nb.top - rb.top; // 顶部对齐
        target.style.marginTop = Math.round(fix * 10) / 10 + 'px';
    }

    function elVisible(el) {
        var r = el.getBoundingClientRect();
        if (r.width <= 0 || r.height <= 0) {
            return false;
        }
        var style = window.getComputedStyle(el);
        return style.display !== 'none' && style.visibility !== 'hidden';
    }

    // ===================== 定位工具栏容器 =====================
    function pickContainer() {
        // 策略1：按已知类名找（只排除 display:none 的实例）
        var selectors = ['.magic-toolbar-header-buttons', '.magic-toolbar-header', '.magic-toolbar'];
        for (var s = 0; s < selectors.length; s++) {
            var list = document.querySelectorAll(selectors[s]);
            for (var i = 0; i < list.length; i++) {
                var el = list[i];
                var r = el.getBoundingClientRect();
                if (r.width > 100 && r.height > 10 && r.top < 300 && elVisible(el)) {
                    return { el: el, by: 'class:' + el.className };
                }
            }
        }
        // 策略2：视觉特征——页面上方、横向、有一定高度的长条（工具栏）
        var best = null;
        var divs = document.querySelectorAll('div');
        for (var d = 0; d < divs.length; d++) {
            var div = divs[d];
            var rect = div.getBoundingClientRect();
            if (rect.top >= 0 && rect.top < 80 && rect.height > 24 && rect.height < 72
                && rect.width > window.innerWidth * 0.7 && div.childElementCount >= 3
                && elVisible(div)) {
                // 取最"薄"的一条，避免选到整个应用外壳
                if (!best || rect.height < best.getBoundingClientRect().height) {
                    best = div;
                }
            }
        }
        if (best) {
            return { el: best, by: 'bar:' + best.className };
        }
        return null;
    }

    function removeBtns() {
        if (btn && btn.parentElement) {
            btn.parentElement.removeChild(btn);
        }
        if (commitBtn && commitBtn.parentElement) {
            commitBtn.parentElement.removeChild(commitBtn);
        }
        if (docBtn && docBtn.parentElement) {
            docBtn.parentElement.removeChild(docBtn);
        }
        if (historyBtn && historyBtn.parentElement) {
            historyBtn.parentElement.removeChild(historyBtn);
        }
    }

    // 固定定位：紧贴在工具栏右端（提交在左，拉取在右）
    function placeFixed(rect) {
        removeBtns();
        var top = rect.top + Math.max(0, (rect.height - 22) / 2);
        docBtn = buildButton(null, 'magic-git-doc-btn', DOC_PATHS, DOC_TEXT, openDocExportPanel);
        docBtn.style.cssText += ' position: fixed; z-index: 2147483647; top: ' + top + 'px; left: ' + (rect.right - 128) + 'px;';
        historyBtn = buildButton(null, 'magic-git-history-btn', HISTORY_PATHS, HISTORY_TEXT, openHistoryPanel);
        historyBtn.style.cssText += ' position: fixed; z-index: 2147483647; top: ' + top + 'px; left: ' + (rect.right - 152) + 'px;';
        commitBtn = buildButton(null, 'magic-git-commit-btn', COMMIT_PATHS, COMMIT_TEXT, showCommitDialog);
        commitBtn.style.cssText += ' position: fixed; z-index: 2147483647; top: ' + top + 'px; left: ' + (rect.right - 104) + 'px;';
        btn = buildButton(null, 'magic-git-sync-btn', SYNC_PATHS, BTN_TEXT, doSync);
        btn.style.cssText += ' position: fixed; z-index: 2147483647; top: ' + top + 'px; left: ' + (rect.right - 80) + 'px;';
        document.body.appendChild(historyBtn);
        document.body.appendChild(docBtn);
        document.body.appendChild(commitBtn);
        document.body.appendChild(btn);
        applyPullButtonState();
        console.log('[git-sync] 已切换为固定定位，位于工具栏右端');
    }

    // ===================== 注入（幂等，Vue 重渲染后自动补挂） =====================
    function ensureInjected() {
        if (btn && commitBtn && docBtn && historyBtn && btn.parentElement && commitBtn.parentElement
            && docBtn.parentElement && historyBtn.parentElement) {
            return; // 已正常挂载（含固定定位模式）
        }
        var found = null;
        // 优先复用缓存的容器（避免每次都全页扫描 div 引发布局重排）
        if (lastContainer && document.body.contains(lastContainer) && elVisible(lastContainer)) {
            found = { el: lastContainer, by: 'cache' };
        } else {
            found = pickContainer();
        }
        if (!found) {
            if (!diagLogged) {
                diagLogged = true;
                console.warn('[git-sync] 未找到工具栏容器（未登录或页面尚未渲染完成）');
            }
            return;
        }
        if (fixedMode) {
            placeFixed(found.el.getBoundingClientRect());
            return;
        }
        removeBtns();
        historyBtn = buildButton(found.el, 'magic-git-history-btn', HISTORY_PATHS, HISTORY_TEXT, openHistoryPanel);
        docBtn = buildButton(found.el, 'magic-git-doc-btn', DOC_PATHS, DOC_TEXT, openDocExportPanel);
        commitBtn = buildButton(found.el, 'magic-git-commit-btn', COMMIT_PATHS, COMMIT_TEXT, showCommitDialog);
        btn = buildButton(found.el, 'magic-git-sync-btn', SYNC_PATHS, BTN_TEXT, doSync);
        found.el.appendChild(historyBtn);
        found.el.appendChild(docBtn);
        found.el.appendChild(commitBtn);
        found.el.appendChild(btn);
        applyPullButtonState();
        lastContainer = found.el;
        console.log('[git-sync] 按钮已放入容器（' + found.by + '）');
        // 等布局稳定后按原生图标校准垂直位置
        setTimeout(function () {
            alignBtn(historyBtn, found.el);
            alignBtn(docBtn, found.el);
            alignBtn(commitBtn, found.el);
            alignBtn(btn, found.el);
        }, 60);

        // 首次注入后诊断一次：按钮是否真的可见
        if (!visibilityChecked) {
            visibilityChecked = true;
            setTimeout(function () {
                if (!btn || !btn.parentElement) {
                    return;
                }
                var r = btn.getBoundingClientRect();
                var shown = r.width > 0 && r.height > 0 && window.getComputedStyle(btn).display !== 'none';
                if (!shown) {
                    console.warn('[git-sync] 容器内按钮不可见，切换为固定定位');
                    fixedMode = true;
                    placeFixed(found.el.getBoundingClientRect());
                } else {
                    console.log('[git-sync] 按钮可见，位置 left=' + Math.round(r.left) + ' top=' + Math.round(r.top));
                }
            }, 800);
        }
    }

    // ===================== 提示与弹窗 =====================
    function showToast(text, isError) {
        var toast = document.createElement('div');
        toast.innerText = text;
        toast.style.cssText = 'position: fixed; top: 60px; right: 20px; z-index: 2147483647; padding: 10px 16px;'
            + ' background: ' + (isError ? '#f56c6c' : '#67c23a') + '; color: #fff; border-radius: 4px;'
            + ' font-size: 13px; box-shadow: 0 2px 8px rgba(0,0,0,.2);';
        document.body.appendChild(toast);
        setTimeout(function () {
            if (toast.parentElement) {
                document.body.removeChild(toast);
            }
        }, 3000);
    }

    // 自动刷新编辑器：先弹出提示框（与冲突处理完成后的提示框一致），短暂停留后刷新页面恢复标签
    function notifyAndReload(text, reloadIds) {
        try {
            window.localStorage.setItem('magic-recent_opened_tab', JSON.stringify(reloadIds || []));
        } catch (e) {
            // 存储不可用时直接刷新
        }
        showToast(text || '正在刷新编辑器...', false);
        setTimeout(function () {
            window.location.reload();
        }, 600);
    }

    // 全屏忙碌遮罩：用于导出文档等需要等待后端加载/校验的操作，避免用户以为点击无响应
    function showBusy(text) {
        ensureOverlayStyle();
        hideBusy();
        var mask = document.createElement('div');
        mask.className = 'mg-busy-mask';
        mask.id = 'mg-busy-mask';
        var box = document.createElement('div');
        box.className = 'mg-busy-box';
        box.textContent = text || '加载中...';
        mask.appendChild(box);
        editorOverlayHost().appendChild(mask);
    }

    function hideBusy() {
        var mask = document.getElementById('mg-busy-mask');
        if (mask && mask.parentNode) {
            mask.parentNode.removeChild(mask);
        }
    }

    function makeDialogBtn(text, primary, danger) {
        ensureOverlayStyle();
        var b = document.createElement('button');
        b.type = 'button';
        b.innerText = text;
        b.className = 'mg-dlg-btn' + (primary ? ' mg-dlg-btn-primary' : '') + (danger ? ' mg-dlg-btn-danger' : '');
        return b;
    }

    // 提交弹窗（选择性提交）：加载本地工作区未提交的变更文件（接口/函数/任务/分组/其他），默认勾选当前账号修改的文件
    // （归属人优先取文件头 updateBy，为空时回退 createBy，与登录账号一致；无法识别账号时默认全选）；
    // 取消勾选后仅提交选中文件，未勾选文件保留在服务器本地工作区；确认后调用选择性提交接口
    function showCommitDialog() {
        if (dialogShown || committing) {
            return;
        }
        ensureOverlayStyle();
        dialogShown = true;
        hideTip();
        var overlayHost = editorOverlayHost();

        var mask = document.createElement('div');
        mask.className = 'mg-dlg-mask';

        var box = document.createElement('div');
        box.className = 'mg-dlg-box mg-commit-box';
        var title = document.createElement('div');
        title.className = 'mg-dlg-title';
        title.textContent = '提交代码';
        box.appendChild(title);

        var sub = document.createElement('div');
        sub.className = 'mg-dlg-sub';
        sub.textContent = '勾选要提交并推送的文件，未勾选的保留在本地。';
        box.appendChild(sub);

        var textarea = document.createElement('textarea');
        textarea.className = 'mg-dlg-input mg-commit-textarea';
        textarea.placeholder = '请输入提交说明（必填）';
        textarea.oninput = function () {
            textarea.style.borderColor = '';
        };
        box.appendChild(textarea);

        // 顶部：全选 + 已选统计
        var head = document.createElement('div');
        head.className = 'mg-commit-head';
        var allWrap = document.createElement('div');
        allWrap.className = 'mg-commit-all';
        var allCb = document.createElement('input');
        allCb.type = 'checkbox';
        allCb.className = 'mg-doc-cb-input';
        var allCbId = 'mg-commit-cb-all';
        allCb.id = allCbId;
        var allCbLabel = document.createElement('label');
        allCbLabel.className = 'mg-doc-cb-label';
        allCbLabel.setAttribute('for', allCbId);
        allWrap.appendChild(allCb);
        allWrap.appendChild(allCbLabel);
        var allText = document.createElement('span');
        allText.className = 'mg-doc-label';
        allText.textContent = '全选';
        allText.onclick = function () {
            allCb.click();
        };
        allWrap.appendChild(allText);
        var countEl = document.createElement('span');
        countEl.className = 'mg-commit-count';
        head.appendChild(allWrap);
        head.appendChild(countEl);
        box.appendChild(head);

        // 主体：左侧本地变更文件列表 + 右侧修改内容差异预览
        var bodyWrap = document.createElement('div');
        bodyWrap.className = 'mg-commit-body';
        var left = document.createElement('div');
        left.className = 'mg-commit-left';
        var list = document.createElement('div');
        list.className = 'mg-commit-list';
        var tipEl = document.createElement('div');
        tipEl.className = 'mg-commit-list-tip';
        tipEl.textContent = '点击文件查看修改内容';
        left.appendChild(list);
        left.appendChild(tipEl);
        bodyWrap.appendChild(left);
        var diffPanel = document.createElement('div');
        diffPanel.className = 'mg-commit-diff-panel';
        bodyWrap.appendChild(diffPanel);
        box.appendChild(bodyWrap);

        var footer = document.createElement('div');
        footer.className = 'mg-dlg-footer';
        // 数据库凭证表调整后可立即刷新缓存，无需重启
        var refreshLink = document.createElement('span');
        refreshLink.innerText = '刷新凭证缓存';
        refreshLink.title = '数据库凭证表调整后点击，立即生效（无需重启）';
        refreshLink.className = 'mg-dlg-link';
        refreshLink.onclick = function () {
            refreshCredentialCache();
        };
        footer.appendChild(refreshLink);
        var cancelBtn = makeDialogBtn('取消', false);
        var okBtn = makeDialogBtn('提交', true);
        okBtn.disabled = true;
        footer.appendChild(cancelBtn);
        footer.appendChild(okBtn);
        box.appendChild(footer);

        var files = [];          // 本地变更文件列表
        var selected = {};       // path -> true
        var rowCbs = [];         // 每行复选框，用于全选联动
        var rowEls = {};         // path -> 行元素（用于高亮当前查看的文件）
        var loading = true;
        var loadFailed = false;
        var cbSeq = 0;
        var activePath = '';     // 当前查看修改内容的文件
        var diffCache = {};      // path -> { data } 或 { error }
        var diffSeq = 0;         // 差异请求序号，防止快速切换文件时旧响应覆盖

        function close() {
            dialogShown = false;
            document.removeEventListener('keydown', onKey);
            if (mask.parentElement) {
                mask.parentElement.removeChild(mask);
            }
            if (box.parentElement) {
                box.parentElement.removeChild(box);
            }
        }

        function selectedPaths() {
            var out = [];
            for (var i = 0; i < files.length; i++) {
                if (selected[files[i].path]) {
                    out.push(files[i].path);
                }
            }
            return out;
        }

        function refreshState() {
            var total = files.length;
            var selCount = selectedPaths().length;
            countEl.textContent = total > 0 ? ('已选 ' + selCount + ' / 共 ' + total + ' 个文件') : '';
            allCb.checked = total > 0 && selCount === total;
            allCbLabel.className = 'mg-doc-cb-label' + (selCount > 0 && selCount < total ? ' mg-doc-cb-half' : '');
            allCb.disabled = total === 0;
            okBtn.disabled = loading || loadFailed || total === 0 || selCount === 0;
            okBtn.title = okBtn.disabled
                ? (loading ? '正在读取本地修改...' : (total === 0 ? '本地没有可提交的修改' : '请至少勾选一个要提交的文件'))
                : '提交并推送勾选的文件';
        }

        function showDiffPlaceholder(text) {
            diffPanel.innerHTML = '';
            var el = document.createElement('div');
            el.className = 'mg-doc-empty mg-commit-diff-empty';
            el.textContent = text;
            diffPanel.appendChild(el);
        }

        function appendDiffHead(f, data) {
            var head = document.createElement('div');
            head.className = 'mg-commit-diff-head';
            var pathEl = document.createElement('span');
            pathEl.className = 'mg-hist-file-name';
            pathEl.textContent = (data && data.path) || f.path || '';
            head.appendChild(pathEl);
            var type = String((data && data.changeType) || f.changeType || 'MODIFY').toUpperCase();
            var typeClass = type.toLowerCase();
            if (typeClass !== 'add' && typeClass !== 'modify' && typeClass !== 'delete' && typeClass !== 'conflict') {
                typeClass = 'modify';
            }
            var tagEl = document.createElement('span');
            tagEl.className = 'mg-commit-tag mg-commit-tag-' + typeClass;
            tagEl.textContent = (data && data.changeLabel) || f.changeLabel || type;
            head.appendChild(tagEl);
            diffPanel.appendChild(head);
            return head;
        }

        function renderDiffError(f, message) {
            diffPanel.innerHTML = '';
            appendDiffHead(f, null);
            var errEl = document.createElement('div');
            errEl.className = 'mg-dlg-error mg-commit-diff-empty';
            errEl.textContent = message;
            diffPanel.appendChild(errEl);
        }

        function renderDiff(f, data) {
            diffPanel.innerHTML = '';
            data = data || {};
            var headEl = appendDiffHead(f, data);
            if (data.tooLarge) {
                var largeEl = document.createElement('div');
                largeEl.className = 'mg-doc-empty mg-commit-diff-empty';
                largeEl.textContent = '该文件超过 2MB，暂不展示修改内容，请直接提交或使用本地 Git 工具查看。';
                diffPanel.appendChild(largeEl);
                return;
            }
            var type = String(data.changeType || f.changeType || 'MODIFY').toUpperCase();
            var oldContent = data.oldContent == null ? '' : String(data.oldContent);
            var newContent = data.newContent == null ? '' : String(data.newContent);
            var diff = null;
            var note = '';
            if (type === 'ADD') {
                diff = computeDiff('', newContent);
                note = '本地新增文件，下面为新增的全部内容。';
            } else if (type === 'DELETE') {
                diff = computeDiff(oldContent, '');
                note = '本地已删除该文件，下面为删除前的内容。';
            } else if (type === 'CONFLICT') {
                if (oldContent === newContent) {
                    note = '文件存在合并冲突标记，当前工作区内容与 HEAD 相同。';
                } else {
                    diff = computeDiff(oldContent, newContent);
                    note = '文件存在合并冲突，以下为当前工作区内容相对 HEAD 的差异（需先解决冲突才能提交）。';
                }
            } else if (oldContent === newContent) {
                note = '文件内容与 HEAD 一致（可能仅换行符或文件属性发生变化）。';
            } else {
                diff = computeDiff(oldContent, newContent);
            }
            if (diff) {
                var stats = document.createElement('span');
                stats.className = 'mg-hist-diff-stats';
                stats.textContent = '+ ' + diff.added + ' 行 / - ' + diff.removed + ' 行';
                headEl.appendChild(stats);
            }
            var diffBox = document.createElement('div');
            diffBox.className = 'mg-commit-diff mg-hist-diff';
            renderHistoryDiff(diffBox, diff, note);
            diffPanel.appendChild(diffBox);
        }

        function loadDiff(f) {
            activePath = f.path;
            diffSeq++;
            var seq = diffSeq;
            var cached = diffCache[f.path];
            if (cached) {
                if (cached.error) {
                    renderDiffError(f, cached.error);
                } else {
                    renderDiff(f, cached.data);
                }
                return;
            }
            diffPanel.innerHTML = '';
            var loadingEl = document.createElement('div');
            loadingEl.className = 'mg-doc-empty mg-commit-diff-empty';
            loadingEl.textContent = '正在加载修改内容...';
            diffPanel.appendChild(loadingEl);
            fetch('../git-sync/local-diff?path=' + encodeURIComponent(f.path), {
                method: 'GET',
                headers: { 'Magic-Token': getMagicToken() }
            }).then(function (resp) {
                return resp.json();
            }).then(function (data) {
                if (!data || data.code !== 200) {
                    var msg = (data && data.message) ? data.message : '读取修改内容失败';
                    diffCache[f.path] = { error: msg };
                    if (seq === diffSeq && activePath === f.path) {
                        renderDiffError(f, msg);
                    }
                    return;
                }
                var detail = data.data || {};
                diffCache[f.path] = { data: detail };
                if (seq === diffSeq && activePath === f.path) {
                    renderDiff(f, detail);
                }
            }).catch(function (err) {
                var errMsg = '读取修改内容失败：' + (err && err.message ? err.message : err);
                diffCache[f.path] = { error: errMsg };
                if (seq === diffSeq && activePath === f.path) {
                    renderDiffError(f, errMsg);
                }
            });
        }

        function selectRow(f) {
            if (!f || !f.path) {
                return;
            }
            for (var p in rowEls) {
                if (Object.prototype.hasOwnProperty.call(rowEls, p)) {
                    rowEls[p].classList.remove('mg-commit-row-active');
                }
            }
            if (rowEls[f.path]) {
                rowEls[f.path].classList.add('mg-commit-row-active');
            }
            loadDiff(f);
        }

        function renderList(message) {
            list.innerHTML = '';
            rowCbs = [];
            rowEls = {};
            if (loading) {
                var loadingEl = document.createElement('div');
                loadingEl.className = 'mg-doc-empty';
                loadingEl.textContent = '正在读取本地修改...';
                list.appendChild(loadingEl);
                return;
            }
            if (message) {
                var msgEl = document.createElement('div');
                msgEl.className = loadFailed ? 'mg-dlg-error' : 'mg-doc-empty';
                msgEl.textContent = message;
                list.appendChild(msgEl);
                return;
            }
            if (files.length === 0) {
                var emptyEl = document.createElement('div');
                emptyEl.className = 'mg-doc-empty';
                emptyEl.textContent = '本地没有未提交的修改，无需提交';
                list.appendChild(emptyEl);
                return;
            }
            var labels = { add: '新增', modify: '修改', delete: '删除', conflict: '冲突' };
            var kindLabels = { api: '接口', function: '函数', task: '任务', group: '分组', other: '其他' };
            for (var i = 0; i < files.length; i++) {
                (function (f) {
                    var row = document.createElement('div');
                    row.className = 'mg-commit-row' + (activePath === f.path ? ' mg-commit-row-active' : '');
                    rowEls[f.path] = row;
                    cbSeq++;
                    var cbId = 'mg-commit-cb-' + cbSeq;
                    var wrap = document.createElement('span');
                    wrap.className = 'mg-doc-cb';
                    var cb = document.createElement('input');
                    cb.type = 'checkbox';
                    cb.id = cbId;
                    cb.className = 'mg-doc-cb-input';
                    cb.checked = !!selected[f.path];
                    cb.onchange = function () {
                        if (cb.checked) {
                            selected[f.path] = true;
                        } else {
                            delete selected[f.path];
                        }
                        refreshState();
                    };
                    var cbLabel = document.createElement('label');
                    cbLabel.className = 'mg-doc-cb-label';
                    cbLabel.setAttribute('for', cbId);
                    wrap.appendChild(cb);
                    wrap.appendChild(cbLabel);
                    row.appendChild(wrap);

                    var info = document.createElement('div');
                    info.className = 'mg-commit-info';
                    var line = document.createElement('div');
                    line.className = 'mg-commit-line';
                    var tag = document.createElement('span');
                    var type = String(f.changeType || 'MODIFY').toLowerCase();
                    if (type !== 'add' && type !== 'modify' && type !== 'delete' && type !== 'conflict') {
                        type = 'modify';
                    }
                    tag.className = 'mg-commit-tag mg-commit-tag-' + type;
                    tag.textContent = f.changeLabel || labels[type];
                    line.appendChild(tag);
                    // 实体类型徽标：区分接口 / 函数 / 任务 / 分组 / 其他
                    var kind = String(f.entityType || '').toLowerCase();
                    if (kindLabels[kind]) {
                        var kindEl = document.createElement('span');
                        kindEl.className = 'mg-commit-kind mg-commit-kind-' + kind;
                        kindEl.textContent = f.entityTypeLabel || kindLabels[kind];
                        line.appendChild(kindEl);
                    }
                    var nameEl = document.createElement('span');
                    nameEl.className = 'mg-commit-name';
                    nameEl.textContent = f.name || f.path;
                    line.appendChild(nameEl);
                    if (f.apiPath || f.method) {
                        var apiEl = document.createElement('span');
                        apiEl.className = 'mg-commit-api';
                        apiEl.textContent = (f.method ? f.method + ' ' : '') + (f.apiPath || '');
                        line.appendChild(apiEl);
                    }
                    if (f.updateBy) {
                        var authorEl = document.createElement('span');
                        authorEl.className = 'mg-commit-api';
                        authorEl.textContent = '修改人 ' + f.updateBy;
                        line.appendChild(authorEl);
                    }
                    info.appendChild(line);
                    var pathEl = document.createElement('div');
                    pathEl.className = 'mg-commit-path';
                    pathEl.textContent = f.path;
                    info.appendChild(pathEl);
                    info.onclick = function () {
                        selectRow(f);
                    };
                    row.appendChild(info);
                    list.appendChild(row);
                    rowCbs.push(cb);
                })(files[i]);
            }
        }

        allCb.onchange = function () {
            var checked = !!allCb.checked;
            for (var i = 0; i < files.length; i++) {
                if (checked) {
                    selected[files[i].path] = true;
                } else {
                    delete selected[files[i].path];
                }
            }
            for (var j = 0; j < rowCbs.length; j++) {
                rowCbs[j].checked = checked;
            }
            refreshState();
        };

        function loadChanges() {
            loading = true;
            loadFailed = false;
            files = [];
            selected = {};
            activePath = '';
            diffCache = {};
            diffSeq++;
            showDiffPlaceholder('点击左侧文件查看修改内容');
            refreshState();
            renderList('');
            fetch('../git-sync/local-changes', {
                method: 'GET',
                headers: { 'Magic-Token': getMagicToken() }
            }).then(function (resp) {
                return resp.json();
            }).then(function (data) {
                loading = false;
                if (!data || data.code !== 200) {
                    loadFailed = true;
                    renderList((data && data.message) ? data.message : '读取本地修改失败');
                    refreshState();
                    return;
                }
                var listData = (data.data && data.data.files) || [];
                var currentUser = (data.data && data.data.username) ? String(data.data.username) : '';
                files = [];
                selected = {};
                var ownCount = 0;
                for (var i = 0; i < listData.length; i++) {
                    var item = listData[i];
                    if (!item || !item.path) {
                        continue;
                    }
                    files.push(item);
                    // 默认勾选当前账号修改的文件（归属人取文件头 updateBy，为空时回退 createBy，与当前登录账号一致）；
                    // 无法识别当前账号时保持默认全选，避免无登录/旧数据场景下无可选项
                    if (!currentUser || (item.updateBy && String(item.updateBy) === currentUser)) {
                        selected[item.path] = true;
                        if (currentUser) {
                            ownCount++;
                        }
                    }
                }
                if (currentUser) {
                    sub.textContent = files.length > 0 && ownCount === 0
                        ? '当前账号（' + currentUser + '）没有修改的文件，请手动勾选要提交的文件。'
                        : '默认勾选当前账号（' + currentUser + '）修改的文件，未勾选的保留在本地。';
                }
                renderList('');
                refreshState();
                if (files.length > 0) {
                    // 默认选中第一个文件并展示其修改内容，点击其他文件可切换
                    selectRow(files[0]);
                } else {
                    showDiffPlaceholder('本地没有可查看的修改内容');
                }
            }).catch(function (err) {
                loading = false;
                loadFailed = true;
                renderList('读取本地修改失败：' + err.message);
                refreshState();
                showDiffPlaceholder('读取本地修改失败');
            });
        }

        function onKey(e) {
            if (e.key === 'Escape' || e.keyCode === 27) {
                close();
            }
        }

        mask.onclick = close;
        cancelBtn.onclick = close;
        okBtn.onclick = function () {
            if (okBtn.disabled) {
                return;
            }
            var message = textarea.value.replace(/^\s+|\s+$/g, '');
            if (!message) {
                textarea.style.borderColor = '#f56c6c';
                textarea.focus();
                return;
            }
            var chosen = selectedPaths();
            if (chosen.length === 0) {
                showToast('请至少勾选一个要提交的文件', true);
                return;
            }
            close();
            doCommit(message, chosen);
        };
        document.addEventListener('keydown', onKey);
        overlayHost.appendChild(mask);
        overlayHost.appendChild(box);
        textarea.focus();
        loadChanges();
    }

    // ===================== 保存冲突检测：版本跟踪与 XHR 拦截 =====================
    // 与后端 GitSyncVersionUtils 完全一致的版本哈希（FNV-1a 32 位，8 位十六进制）：
    // 字段顺序 id,name,path,method,script，字段间以 0x01 分隔，每字符先低字节后高字节；
    // script 参与哈希前统一换行符（CRLF/CR -> LF）
    var openVersions = {};   // 接口 id -> { version: 打开/最近保存时的版本哈希, script: 对应脚本, meta: 名称/路径/方法 }
    var forceSaveIds = {};   // 接口 id -> true：冲突面板确认覆盖后，下一次保存携带强制头

    function rot13(s) {
        var out = '';
        for (var i = 0; i < s.length; i++) {
            var c = s.charCodeAt(i);
            if (c >= 65 && c <= 90) {
                out += String.fromCharCode(((c - 65 + 13) % 26) + 65);
            } else if (c >= 97 && c <= 122) {
                out += String.fromCharCode(((c - 97 + 13) % 26) + 97);
            } else {
                out += s.charAt(i);
            }
        }
        return out;
    }

    function fnvString(h, s) {
        if (s === null || s === undefined) {
            return h;
        }
        s = String(s);
        for (var i = 0; i < s.length; i++) {
            var c = s.charCodeAt(i);
            h ^= (c & 0xFF);
            h = Math.imul(h, 0x01000193) >>> 0;
            h ^= ((c >>> 8) & 0xFF);
            h = Math.imul(h, 0x01000193) >>> 0;
        }
        return h;
    }

    function fnvByte(h, b) {
        h ^= (b & 0xFF);
        return Math.imul(h, 0x01000193) >>> 0;
    }

    // 脚本换行符归一化（与后端 GitSyncVersionUtils.normalizeScript 一致）：
    // 磁盘 .ms 文件可能被 Git 转为 CRLF，而 Monaco 编辑器内容始终为 LF，仅换行符不同不算内容变更
    function normalizeScriptForVersion(s) {
        if (s === null || s === undefined) {
            return null;
        }
        return String(s).replace(/\r\n?/g, '\n');
    }

    function versionOfEntity(e) {
        var h = 0x811c9dc5;
        h = fnvString(h, e.id);
        h = fnvByte(h, 1);
        h = fnvString(h, e.name);
        h = fnvByte(h, 1);
        h = fnvString(h, e.path);
        h = fnvByte(h, 1);
        h = fnvString(h, e.method);
        h = fnvByte(h, 1);
        h = fnvString(h, normalizeScriptForVersion(e.script));
        return ('00000000' + (h >>> 0).toString(16)).slice(-8);
    }

    function versionMetaOf(e) {
        if (!e || typeof e !== 'object') {
            return null;
        }
        return {
            name: e.name != null ? String(e.name) : '',
            path: e.path != null ? String(e.path) : '',
            method: e.method != null ? String(e.method) : ''
        };
    }

    // 记录打开/保存后的版本基线与接口信息（用于冲突面板展示名称/路径/方法差异）
    function rememberOpenVersion(entity) {
        if (!entity || !entity.id) {
            return;
        }
        openVersions[String(entity.id)] = {
            version: versionOfEntity(entity),
            script: entity.script != null ? String(entity.script) : '',
            meta: versionMetaOf(entity)
        };
    }

    // 解析编辑器保存请求体（JSON 字符串包裹的 ROT13(Base64(UTF-8 JSON))）
    function parseSaveBody(rawBody) {
        if (!rawBody) {
            return null;
        }
        var raw = String(rawBody).trim();
        if (raw.charAt(0) === '"') {
            raw = raw.substring(1);
            if (raw.charAt(raw.length - 1) === '"') {
                raw = raw.substring(0, raw.length - 1);
            }
        }
        var binary = atob(rot13(raw).trim());
        var json;
        if (window.TextDecoder) {
            var bytes = new Uint8Array(binary.length);
            for (var i = 0; i < binary.length; i++) {
                bytes[i] = binary.charCodeAt(i);
            }
            json = new TextDecoder('utf-8').decode(bytes);
        } else {
            try {
                json = decodeURIComponent(escape(binary));
            } catch (e) {
                json = binary;
            }
        }
        return JSON.parse(json);
    }

    // 反向编码保存请求体（与编辑器一致：JSON 字符串包裹的 ROT13(Base64(UTF-8 JSON))），
    // 用于冲突面板"应用合并结果并保存"时提交合并后的实体
    function encodeSaveBody(entity) {
        var text = encodeURIComponent(JSON.stringify(entity));
        var binary = text.replace(/%([0-9A-F]{2})/g, function (m, hex) {
            return String.fromCharCode(parseInt(hex, 16));
        });
        return JSON.stringify(rot13(btoa(binary)));
    }

    function readJsonResponse(xhr) {
        try {
            if (xhr.readyState !== 4) {
                return null;
            }
            var text = xhr.responseText;
            if (!text) {
                return null;
            }
            return JSON.parse(text);
        } catch (e) {
            return null;
        }
    }

    // 将 409 冲突响应伪装为保存成功，让编辑器正常结束保存流程（不弹通用错误框），实际由冲突面板接管
    function fakeSaveSuccess(xhr, id) {
        try {
            var fakeText = JSON.stringify({ code: 1, message: 'conflict', data: id || '' });
            var fakeObj = { code: 1, message: 'conflict', data: id || '' };
            Object.defineProperty(xhr, 'responseText', { configurable: true, get: function () { return fakeText; } });
            Object.defineProperty(xhr, 'response', {
                configurable: true,
                get: function () { return xhr.responseType === 'json' ? fakeObj : fakeText; }
            });
        } catch (e) {
            // 个别浏览器禁止覆写实例属性时退回原始响应
        }
    }

    function wrapCallbacks(xhr, check) {
        var names = ['onreadystatechange', 'onload', 'onloadend'];
        for (var i = 0; i < names.length; i++) {
            (function (prop) {
                if (typeof xhr[prop] !== 'function' || !xhr[prop]) {
                    return;
                }
                var orig = xhr[prop];
                xhr[prop] = function () {
                    try {
                        check();
                    } catch (e) {
                        console.warn('[git-sync] 响应处理异常', e);
                    }
                    return orig.apply(this, arguments);
                };
            })(names[i]);
        }
    }

    // ===================== 当前接口识别（多标签切换） =====================
    // 编辑器点击已打开的标签时只切换内部选中项，不会重新请求 /resource/file/{id}；
    // 因此仅依赖详情响应更新 currentApi 会停留在最后一次请求的接口。
    // 这里缓存每个接口的 id/名称/路径/方法，并在打开历史面板前按标签栏选中项刷新 currentApi。
    function rememberApiInfo(info) {
        if (!info || !info.id) {
            return null;
        }
        var id = String(info.id);
        var name = info.name ? String(info.name) : '';
        var previous = apiInfoById[id];
        var normalized = {
            id: id,
            name: name,
            path: info.path ? String(info.path) : '',
            method: info.method ? String(info.method) : ''
        };
        apiInfoById[id] = normalized;
        if (previous && previous.name && previous.name !== name) {
            removeApiInfoName(previous.name, id);
        }
        if (name) {
            var list = apiInfoByName[name] || (apiInfoByName[name] = []);
            var exists = false;
            for (var i = 0; i < list.length; i++) {
                if (String(list[i].id) === id) {
                    list[i] = normalized;
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                list.push(normalized);
            }
        }
        return normalized;
    }

    function removeApiInfoName(name, id) {
        var list = apiInfoByName[name];
        if (!list) {
            return;
        }
        for (var i = list.length - 1; i >= 0; i--) {
            if (String(list[i].id) === id) {
                list.splice(i, 1);
            }
        }
        if (list.length === 0) {
            delete apiInfoByName[name];
        }
    }

    // 读取编辑器顶部标签栏当前选中的接口标签名（li.selected 的第一个直接文本节点）
    function selectedScriptTabName() {
        try {
            var li = document.querySelector('.magic-tab.magic-script-tab li.selected');
            if (!li) {
                return '';
            }
            for (var i = 0; i < li.childNodes.length; i++) {
                var node = li.childNodes[i];
                if (node.nodeType === 3) {
                    var text = (node.nodeValue || '').replace(/^\s+|\s+$/g, '');
                    if (text) {
                        return text;
                    }
                }
            }
        } catch (e) {
            // 忽略 DOM 查询异常
        }
        return '';
    }

    function pickApiInfoByName(name) {
        var list = apiInfoByName[name];
        if (!list || list.length === 0) {
            return null;
        }
        // 不同分组可能存在同名接口：优先保留当前已记录的接口 id
        if (currentApi && currentApi.id) {
            for (var i = 0; i < list.length; i++) {
                if (String(list[i].id) === String(currentApi.id)) {
                    return list[i];
                }
            }
        }
        return list[0];
    }

    // 根据顶部标签栏当前选中的标签刷新 currentApi；返回同步后的 currentApi
    function syncCurrentApiFromTabs() {
        var name = selectedScriptTabName();
        if (!name) {
            return currentApi;
        }
        var matched = pickApiInfoByName(name);
        if (matched) {
            currentApi = {
                id: String(matched.id),
                name: matched.name || '',
                path: matched.path || '',
                method: matched.method || ''
            };
        } else {
            // 选中标签的信息尚未缓存：清空而不是沿用上一个接口，避免历史面板显示错误接口
            currentApi = null;
        }
        return currentApi;
    }

    // 解析 GET /resource 返回的资源树，预填充接口信息缓存（树节点为 {node:{...}, children:[...]}）
    function collectResourceTreeInfo(treeMap) {
        if (!treeMap || typeof treeMap !== 'object') {
            return;
        }
        for (var type in treeMap) {
            if (Object.prototype.hasOwnProperty.call(treeMap, type)) {
                collectResourceTreeNode(treeMap[type]);
            }
        }
    }

    function collectResourceTreeNode(treeNode) {
        if (!treeNode || typeof treeNode !== 'object') {
            return;
        }
        var node = treeNode.node;
        if (node && node.id && node.name
            && (node.groupId !== undefined || node.method !== undefined || node.script !== undefined)) {
            rememberApiInfo({
                id: node.id,
                name: node.name,
                path: node.path || '',
                method: node.method || ''
            });
        }
        var children = treeNode.children;
        if (children && children.length) {
            for (var i = 0; i < children.length; i++) {
                collectResourceTreeNode(children[i]);
            }
        }
    }

    function hookResourceRequest(xhr) {
        var finished = false;
        wrapCallbacks(xhr, function () {
            if (finished) {
                return;
            }
            var data = readJsonResponse(xhr);
            if (!data) {
                return;
            }
            finished = true;
            if (data.code === 1 && data.data) {
                collectResourceTreeInfo(data.data);
            }
        });
    }

    function hookSaveRequest(xhr, url, body) {
        var entity = null;
        try {
            entity = parseSaveBody(body);
        } catch (e) {
            entity = null;
        }
        // 仅带脚本字段的实体（接口/函数）参与冲突检测，分组等不做处理
        if (!entity || typeof entity.script !== 'string') {
            return;
        }
        var id = entity.id ? String(entity.id) : '';
        var base = id ? openVersions[id] : null;
        if (base && !xhr.__mgHeaders['Magic-Base-Version'] && !xhr.__mgHeaders['magic-base-version']) {
            try {
                xhr.setRequestHeader('Magic-Base-Version', base.version);
            } catch (e) {
                // 请求头设置失败时后端不做冲突检测，直接放行
            }
        }
        if (id && forceSaveIds[id]) {
            try {
                xhr.setRequestHeader('Magic-Force-Save', 'true');
            } catch (e) {
                // 忽略
            }
            delete forceSaveIds[id];
        }
        var context = { url: url, body: body, headers: xhr.__mgHeaders || {}, entity: entity };
        var finished = false;
        wrapCallbacks(xhr, function () {
            if (finished) {
                return;
            }
            var data = readJsonResponse(xhr);
            if (!data) {
                return;
            }
            if (data.code === 409 && data.data) {
                finished = true;
                fakeSaveSuccess(xhr, data.data.id);
                handleSaveConflict(data.data, context);
                return;
            }
            if (data.code === 1) {
                finished = true;
                var newId = data.data ? String(data.data) : id;
                if (newId) {
                    var entityCopy = {};
                    for (var k in entity) {
                        if (Object.prototype.hasOwnProperty.call(entity, k)) {
                            entityCopy[k] = entity[k];
                        }
                    }
                    entityCopy.id = newId;
                    rememberOpenVersion(entityCopy);
                }
                // 保存成功后同步接口信息缓存（含重命名），供代码历史解析最新文件路径
                if (newId || id) {
                    var savedInfo = rememberApiInfo({
                        id: newId || id,
                        name: entity.name || '',
                        path: entity.path || '',
                        method: entity.method || ''
                    });
                    if (savedInfo && (!currentApi || String(currentApi.id) === String(savedInfo.id))) {
                        currentApi = {
                            id: savedInfo.id,
                            name: savedInfo.name,
                            path: savedInfo.path,
                            method: savedInfo.method
                        };
                    }
                }
            }
        });
    }

    function hookDetailRequest(xhr) {
        var finished = false;
        wrapCallbacks(xhr, function () {
            if (finished) {
                return;
            }
            var data = readJsonResponse(xhr);
            if (!data) {
                return;
            }
            finished = true;
            if (data.code === 1 && data.data && data.data.id && typeof data.data.script === 'string') {
                var entity = data.data;
                rememberOpenVersion(entity);
                // 缓存接口信息；多标签恢复时详情响应可能乱序，按标签栏当前选中项校准 currentApi
                var detailInfo = rememberApiInfo({
                    id: String(entity.id),
                    name: entity.name || '',
                    path: entity.path || '',
                    method: entity.method || ''
                });
                if (detailInfo) {
                    if (selectedScriptTabName()) {
                        syncCurrentApiFromTabs();
                    } else if (!currentApi) {
                        // 标签栏尚未渲染时先记录最近打开的接口，打开历史面板前会再次按标签校准
                        currentApi = {
                            id: detailInfo.id,
                            name: detailInfo.name,
                            path: detailInfo.path,
                            method: detailInfo.method
                        };
                    }
                }
            }
        });
    }

    // 安装 XHR 拦截：打开接口时记录版本标识；保存时自动携带基线版本并处理冲突/更新版本
    (function installXhrHook() {
        if (!window.XMLHttpRequest || window.__MAGIC_GIT_SYNC_XHR_HOOKED__) {
            return;
        }
        window.__MAGIC_GIT_SYNC_XHR_HOOKED__ = true;
        var proto = window.XMLHttpRequest.prototype;
        var origOpen = proto.open;
        var origSetHeader = proto.setRequestHeader;
        var origSend = proto.send;
        proto.open = function (method, url) {
            try {
                this.__mgMethod = String(method || 'GET').toUpperCase();
                this.__mgUrl = String(url || '');
                this.__mgHeaders = {};
            } catch (e) {
                // 忽略
            }
            return origOpen.apply(this, arguments);
        };
        proto.setRequestHeader = function (name, value) {
            try {
                if (this.__mgHeaders) {
                    this.__mgHeaders[String(name)] = value;
                }
            } catch (e) {
                // 忽略
            }
            return origSetHeader.apply(this, arguments);
        };
        proto.send = function (body) {
            try {
                var url = this.__mgUrl || '';
                var method = this.__mgMethod || 'GET';
                if (method === 'POST' && /\/resource\/file\/[^\/]+\/save(\?|$)/.test(url)) {
                    hookSaveRequest(this, url, body);
                } else if (method === 'GET' && /\/resource\/file\/[^\/?]+(\?|$)/.test(url)) {
                    hookDetailRequest(this);
                } else if (method === 'GET' && /\/resource(\?|$)/.test(url)) {
                    hookResourceRequest(this);
                }
            } catch (e) {
                console.warn('[git-sync] XHR 拦截异常', e);
            }
            return origSend.apply(this, arguments);
        };
    })();

    // ===================== 冲突三栏对比与解决面板 =====================
    function normalizedLines(text) {
        return String(text == null ? '' : text).replace(/\r\n/g, '\n').split('\n');
    }

    // 行级 diff（LCS）：返回 { rows:[{t:'same'|'add'|'del', text, oldNum, newNum}], added, removed }
    function computeDiff(baseText, newText) {
        var a = normalizedLines(baseText);
        var b = normalizedLines(newText);
        var rows = [];
        var added = 0;
        var removed = 0;
        var n = a.length;
        var m = b.length;
        if (n * m > 640000) {
            // 超大脚本降级为逐行对齐比较，避免 DP 内存占用过大
            var max = Math.max(n, m);
            for (var i = 0; i < max; i++) {
                if (i < n && i < m && a[i] === b[i]) {
                    rows.push({ t: 'same', text: b[i], oldNum: i + 1, newNum: i + 1 });
                } else if (i < n && i < m) {
                    rows.push({ t: 'del', text: a[i], oldNum: i + 1, newNum: null });
                    rows.push({ t: 'add', text: b[i], oldNum: null, newNum: i + 1 });
                    added++;
                    removed++;
                } else if (i < m) {
                    rows.push({ t: 'add', text: b[i], oldNum: null, newNum: i + 1 });
                    added++;
                } else {
                    rows.push({ t: 'del', text: a[i], oldNum: i + 1, newNum: null });
                    removed++;
                }
            }
            return { rows: rows, added: added, removed: removed };
        }
        var dp = [];
        for (var x = 0; x <= n; x++) {
            dp.push(new Int32Array(m + 1));
        }
        for (var p = n - 1; p >= 0; p--) {
            for (var q = m - 1; q >= 0; q--) {
                dp[p][q] = a[p] === b[q] ? dp[p + 1][q + 1] + 1 : Math.max(dp[p + 1][q], dp[p][q + 1]);
            }
        }
        var i2 = 0;
        var j2 = 0;
        while (i2 < n && j2 < m) {
            if (a[i2] === b[j2]) {
                rows.push({ t: 'same', text: b[j2], oldNum: i2 + 1, newNum: j2 + 1 });
                i2++;
                j2++;
            } else if (dp[i2 + 1][j2] >= dp[i2][j2 + 1]) {
                rows.push({ t: 'del', text: a[i2], oldNum: i2 + 1, newNum: null });
                i2++;
                removed++;
            } else {
                rows.push({ t: 'add', text: b[j2], oldNum: null, newNum: j2 + 1 });
                j2++;
                added++;
            }
        }
        while (i2 < n) {
            rows.push({ t: 'del', text: a[i2], oldNum: i2 + 1, newNum: null });
            i2++;
            removed++;
        }
        while (j2 < m) {
            rows.push({ t: 'add', text: b[j2], oldNum: null, newNum: j2 + 1 });
            j2++;
            added++;
        }
        return { rows: rows, added: added, removed: removed };
    }

    // 将 diff 行中连续的变更聚合为修改块（hunk），记录其对应基线行范围与替换行
    function collectHunks(rows) {
        var hunks = [];
        var current = null;
        var baseConsumed = 0;
        for (var i = 0; i < rows.length; i++) {
            var r = rows[i];
            if (r.t === 'same') {
                if (current) {
                    current.endRow = i - 1;
                    hunks.push(current);
                    current = null;
                }
                baseConsumed++;
            } else {
                if (!current) {
                    current = { startRow: i, endRow: i, baseStart: baseConsumed, removed: 0, addedLines: [] };
                }
                if (r.t === 'del') {
                    current.removed++;
                    baseConsumed++;
                } else if (r.t === 'add') {
                    current.addedLines.push(r.text);
                }
                current.endRow = i;
            }
        }
        if (current) {
            hunks.push(current);
        }
        return hunks;
    }

    // ===================== 三方合并模型（基线 + 本地 + 远端） =====================
    // 判断两个改动块在基线区间上是否真正重叠（端点相邻、区间起点/终点处的插入不算重叠，可自动拼合）
    function hunkRangesOverlap(aStart, aEnd, bStart, bEnd) {
        if (aStart === aEnd && bStart === bEnd) {
            return aStart === bStart;
        }
        if (aStart === aEnd) {
            return aStart > bStart && aStart < bEnd;
        }
        if (bStart === bEnd) {
            return bStart > aStart && bStart < aEnd;
        }
        return aStart < bEnd && bStart < aEnd;
    }

    // 将某侧 hunk 按基线位置展开为行数组（区间 [from, to) 内未改动的基线行原样保留）
    function renderSideLines(baseLines, hunks, from, to) {
        var out = [];
        var pos = from;
        for (var i = 0; i < hunks.length; i++) {
            var h = hunks[i];
            for (var j = pos; j < h.baseStart; j++) {
                out.push(baseLines[j]);
            }
            for (var k = 0; k < h.addedLines.length; k++) {
                out.push(h.addedLines[k]);
            }
            pos = h.baseStart + h.removed;
        }
        for (var m = pos; m < to; m++) {
            out.push(baseLines[m]);
        }
        return out;
    }

    function appendLineArray(target, lines) {
        for (var i = 0; i < lines.length; i++) {
            target.push(lines[i]);
        }
    }

    // 两组行取并集：相同的行只保留一次，各自独有的行都保留（本地独有行在前、远端独有行在后）
    function unionMergeLines(localLines, remoteLines) {
        if (localLines.join('\n') === remoteLines.join('\n')) {
            return localLines.slice();
        }
        if (localLines.length === 0) {
            return remoteLines.slice();
        }
        if (remoteLines.length === 0) {
            return localLines.slice();
        }
        var d = computeDiff(localLines.join('\n'), remoteLines.join('\n'));
        var merged = [];
        for (var i = 0; i < d.rows.length; i++) {
            merged.push(d.rows[i].text);
        }
        return merged;
    }

    // 两侧修改都保留：不重叠的改动分别展开；真正重叠的改动对本地与远端的替换内容做行级并集（相同行去重，不同行都保留）
    function renderBothLines(baseLines, localHunks, remoteHunks, from, to) {
        var items = [];
        for (var i = 0; i < localHunks.length; i++) {
            items.push({ side: 'local', baseStart: localHunks[i].baseStart, removed: localHunks[i].removed, addedLines: localHunks[i].addedLines });
        }
        for (var j = 0; j < remoteHunks.length; j++) {
            items.push({ side: 'remote', baseStart: remoteHunks[j].baseStart, removed: remoteHunks[j].removed, addedLines: remoteHunks[j].addedLines });
        }
        items.sort(function (a, b) {
            if (a.baseStart !== b.baseStart) {
                return a.baseStart - b.baseStart;
            }
            return a.removed - b.removed;
        });
        var out = [];
        var pos = from;
        var idx = 0;
        while (idx < items.length) {
            var first = items[idx];
            var gStart = first.baseStart;
            var gEnd = first.baseStart + first.removed;
            var group = [first];
            var k = idx + 1;
            while (k < items.length && hunkRangesOverlap(gStart, gEnd, items[k].baseStart, items[k].baseStart + items[k].removed)) {
                var itEnd = items[k].baseStart + items[k].removed;
                if (itEnd > gEnd) {
                    gEnd = itEnd;
                }
                group.push(items[k]);
                k++;
            }
            for (var m1 = pos; m1 < gStart; m1++) {
                out.push(baseLines[m1]);
            }
            var localAdded = [];
            var remoteAdded = [];
            for (var g = 0; g < group.length; g++) {
                var target = group[g].side === 'local' ? localAdded : remoteAdded;
                appendLineArray(target, group[g].addedLines);
            }
            if (localAdded.join('\n') === remoteAdded.join('\n')) {
                appendLineArray(out, localAdded);
            } else {
                appendLineArray(out, unionMergeLines(localAdded, remoteAdded));
            }
            pos = gEnd;
            idx = k;
        }
        for (var m2 = pos; m2 < to; m2++) {
            out.push(baseLines[m2]);
        }
        return out;
    }

    // 根据各合并块当前选择生成完整合并结果文本
    function buildMergeText(baseLines, blocks) {
        var out = [];
        var pos = 0;
        for (var i = 0; i < blocks.length; i++) {
            var b = blocks[i];
            for (var j = pos; j < b.baseStart; j++) {
                out.push(baseLines[j]);
            }
            if (b.state === 'base') {
                for (var b1 = b.baseStart; b1 < b.baseEnd; b1++) {
                    out.push(baseLines[b1]);
                }
            } else if (b.state === 'remote') {
                appendLineArray(out, renderSideLines(baseLines, b.remoteHunks, b.baseStart, b.baseEnd));
            } else if (b.state === 'both') {
                appendLineArray(out, renderBothLines(baseLines, b.localHunks, b.remoteHunks, b.baseStart, b.baseEnd));
            } else if (b.state === 'custom') {
                appendLineArray(out, b.customLines || []);
            } else {
                appendLineArray(out, renderSideLines(baseLines, b.localHunks, b.baseStart, b.baseEnd));
            }
            pos = b.baseEnd;
        }
        for (var k = pos; k < baseLines.length; k++) {
            out.push(baseLines[k]);
        }
        return out.join('\n');
    }

    // 按基线区间聚类两侧改动块：单侧改动或两侧改动一致时自动合并，不再要求用户逐块手点；
    // 两侧真正改到同一区域且结果不同时才形成“冲突块”，可逐块选择 本地 / 远端 / 都保留 / 基线 / 自由组合（行级混选）
    function buildMergeBlocks(baseText, localDiff, remoteDiff) {
        var baseLines = normalizedLines(baseText);
        var localHunks = collectHunks(localDiff.rows);
        var remoteHunks = collectHunks(remoteDiff.rows);
        var items = [];
        var li;
        var ri;
        for (li = 0; li < localHunks.length; li++) {
            localHunks[li].__side = 'local';
            items.push(localHunks[li]);
        }
        for (ri = 0; ri < remoteHunks.length; ri++) {
            remoteHunks[ri].__side = 'remote';
            items.push(remoteHunks[ri]);
        }
        // 同基线位置时：零长度插入（removed=0）排在替换块之前，保证展开顺序正确
        items.sort(function (a, b) {
            if (a.baseStart !== b.baseStart) {
                return a.baseStart - b.baseStart;
            }
            return a.removed - b.removed;
        });
        var blocks = [];
        var cur = null;
        for (var i = 0; i < items.length; i++) {
            var it = items[i];
            var itStart = it.baseStart;
            var itEnd = it.baseStart + it.removed;
            if (cur && hunkRangesOverlap(cur.baseStart, cur.baseEnd, itStart, itEnd)) {
                if (itStart < cur.baseStart) {
                    cur.baseStart = itStart;
                }
                if (itEnd > cur.baseEnd) {
                    cur.baseEnd = itEnd;
                }
                if (it.__side === 'local') {
                    cur.localHunks.push(it);
                } else {
                    cur.remoteHunks.push(it);
                }
            } else {
                cur = { baseStart: itStart, baseEnd: itEnd, localHunks: [], remoteHunks: [], customLines: null, customPick: null };
                if (it.__side === 'local') {
                    cur.localHunks.push(it);
                } else {
                    cur.remoteHunks.push(it);
                }
                blocks.push(cur);
            }
        }
        for (var bi = 0; bi < blocks.length; bi++) {
            var block = blocks[bi];
            block.index = bi + 1;
            block.hasLocal = block.localHunks.length > 0;
            block.hasRemote = block.remoteHunks.length > 0;
            block.localLines = renderSideLines(baseLines, block.localHunks, block.baseStart, block.baseEnd);
            block.remoteLines = renderSideLines(baseLines, block.remoteHunks, block.baseStart, block.baseEnd);
            var localText = block.localLines.join('\n');
            var remoteText = block.remoteLines.join('\n');
            // 两侧都改到同一区域且结果不同才算冲突；两侧做了完全相同的修改不算冲突
            block.conflict = block.hasLocal && block.hasRemote && localText !== remoteText;
            if (!block.conflict) {
                block.state = block.hasLocal ? 'local' : 'remote';
            } else {
                // 冲突默认保留我的修改，不静默覆盖
                block.state = 'local';
            }
            block.buttons = [];
            for (var lj = 0; lj < block.localHunks.length; lj++) {
                block.localHunks[lj].__block = block;
            }
            for (var rj = 0; rj < block.remoteHunks.length; rj++) {
                block.remoteHunks[rj].__block = block;
            }
        }
        return { baseLines: baseLines, blocks: blocks, localHunks: localHunks, remoteHunks: remoteHunks };
    }

    function buildDiffColumn(title, subtitle, diff, plainLines, resolveHunkActions, hunkList) {
        var col = document.createElement('div');
        col.className = 'mg-dlg-col';
        var head = document.createElement('div');
        head.className = 'mg-dlg-col-head';
        var titleEl = document.createElement('div');
        titleEl.textContent = title;
        titleEl.style.cssText = 'font-size:13px;font-weight:600;color:var(--header-title-color,var(--main-color,#303133));';
        var subEl = document.createElement('div');
        subEl.textContent = subtitle;
        subEl.style.cssText = 'font-size:12px;color:var(--header-default-color,#909399);margin-top:2px;';
        head.appendChild(titleEl);
        head.appendChild(subEl);
        col.appendChild(head);
        var body = document.createElement('div');
        body.className = 'mg-dlg-col-body';
        var rows = diff ? diff.rows : (plainLines || []).map(function (t, idx) {
            return { t: 'same', text: t, oldNum: idx + 1, newNum: null };
        });
        var hunkMap = {};
        if (diff && resolveHunkActions) {
            var hunks = hunkList || collectHunks(diff.rows);
            for (var h = 0; h < hunks.length; h++) {
                hunkMap[hunks[h].startRow] = hunks[h];
            }
        }
        if (rows.length === 0) {
            var empty = document.createElement('div');
            empty.textContent = '（空）';
            empty.style.cssText = 'padding:0 10px;color:var(--header-default-color,#909399);';
            body.appendChild(empty);
        }
        for (var i = 0; i < rows.length; i++) {
            var row = rows[i];
            var line = document.createElement('div');
            line.className = 'mg-dlg-diff-line' + (row.t === 'add' ? ' mg-dlg-diff-add' : '')
                + (row.t === 'del' ? ' mg-dlg-diff-del' : '');
            var ln = document.createElement('span');
            ln.className = 'mg-dlg-ln';
            var lineNo = diff ? (row.newNum != null ? row.newNum : row.oldNum) : row.oldNum;
            ln.textContent = lineNo != null ? String(lineNo) : '';
            line.appendChild(ln);
            var code = document.createElement('span');
            code.className = 'mg-dlg-code';
            var prefix = row.t === 'add' ? '+ ' : (row.t === 'del' ? '- ' : '  ');
            code.textContent = prefix + row.text;
            line.appendChild(code);
            if (hunkMap[i]) {
                (function (hunk) {
                    var actionEls = resolveHunkActions(hunk);
                    if (!actionEls) {
                        return;
                    }
                    for (var a = 0; a < actionEls.length; a++) {
                        line.appendChild(actionEls[a]);
                    }
                })(hunkMap[i]);
            }
            body.appendChild(line);
        }
        col.appendChild(body);
        return col;
    }

    // 构造保存/重放请求头：大小写不敏感去重，原请求可能携带小写 magic-token，
    // 统一只保留一个 Magic-Token，避免 fetch 合并为 "token, token" 导致 token 无效
    function buildSaveHeadersForReplay(originHeaders, baseVersion, force) {
        var headers = {};
        var originToken = '';
        var origin = originHeaders || {};
        for (var hk in origin) {
            if (!Object.prototype.hasOwnProperty.call(origin, hk)) {
                continue;
            }
            var lowerKey = hk.toLowerCase();
            if (lowerKey === 'magic-force-save' || lowerKey === 'magic-base-version'
                || lowerKey === 'content-type') {
                continue;
            }
            if (lowerKey === 'magic-token') {
                if (!originToken) {
                    originToken = origin[hk];
                }
                continue;
            }
            headers[hk] = origin[hk];
        }
        headers['Content-Type'] = 'application/json;charset=UTF-8';
        if (force) {
            headers['Magic-Force-Save'] = 'true';
        }
        if (baseVersion) {
            headers['Magic-Base-Version'] = baseVersion;
        }
        var token = originToken || getMagicToken();
        if (token) {
            headers['Magic-Token'] = token;
        }
        return headers;
    }

    // 携带 Magic-Force-Save 重放保存请求（保留我的修改并覆盖）
    function replayForceSaveRequest(entry) {
        var headers = buildSaveHeadersForReplay(entry.headers, entry.latestVersion, true);
        return fetch(entry.url, { method: 'POST', headers: headers, body: entry.body }).then(function (resp) {
            return resp.json();
        });
    }

    // 覆盖保存成功后同步本地版本基线
    function updateOpenVersionAfterForceSave(entry) {
        var entityCopy = {};
        for (var key in entry.entity) {
            if (Object.prototype.hasOwnProperty.call(entry.entity, key)) {
                entityCopy[key] = entry.entity[key];
            }
        }
        entityCopy.id = entry.id;
        rememberOpenVersion(entityCopy);
    }

    // “自由组合”行级挑选弹窗：列出某个冲突块里本地与远端的全部代码行，逐行勾选、同时使用两边的代码。
    // 组合顺序：先本地勾选行（保持原顺序），再远端勾选行（保持原顺序）；应用后可在合并结果编辑区继续调整
    function openConflictBlockComposer(block, onApply) {
        ensureOverlayStyle();
        var overlayHost = editorOverlayHost();
        if (conflictComposerCloser) {
            conflictComposerCloser();
        }
        var mask = document.createElement('div');
        mask.className = 'mg-dlg-mask';
        var box = document.createElement('div');
        box.className = 'mg-dlg-box mg-compose-box';
        box.style.cssText = 'width:720px;max-width:94vw;max-height:84vh;';

        var title = document.createElement('div');
        title.className = 'mg-dlg-title';
        title.textContent = '自由组合：冲突块 #' + block.index + '（本地与远端一起使用）';
        box.appendChild(title);
        var sub = document.createElement('div');
        sub.className = 'mg-dlg-sub';
        sub.textContent = '勾选要保留的代码行（本地在前、远端在后），应用后可在合并结果中继续调整。';
        box.appendChild(sub);

        var list = document.createElement('div');
        list.className = 'mg-compose-list';
        box.appendChild(list);
        var pickRows = [];

        function initialChecked(side, idx) {
            var st = block.state;
            if (st === 'custom' && block.customPick && block.customPick[side]) {
                return !!block.customPick[side][idx];
            }
            if (st === 'local') {
                return side === 'local';
            }
            if (st === 'remote') {
                return side === 'remote';
            }
            if (st === 'both') {
                return true;
            }
            // 基线状态：两侧都不预勾选，由用户自行挑选
            return false;
        }

        function addRow(side, text, idx) {
            var row = document.createElement('label');
            row.className = 'mg-compose-row mg-compose-' + side;
            var cb = document.createElement('input');
            cb.type = 'checkbox';
            cb.className = 'mg-compose-cb';
            cb.checked = initialChecked(side, idx);
            var tag = document.createElement('span');
            tag.className = 'mg-compose-tag';
            tag.textContent = side === 'local' ? '本地' : '远端';
            var code = document.createElement('span');
            code.className = 'mg-compose-code';
            code.textContent = text === '' ? ' ' : text;
            row.appendChild(cb);
            row.appendChild(tag);
            row.appendChild(code);
            list.appendChild(row);
            pickRows.push({ side: side, text: text, cb: cb });
        }

        function addGroup(titleText, side, lines) {
            var head = document.createElement('div');
            head.className = 'mg-compose-group-title';
            head.textContent = titleText + '（' + lines.length + ' 行）';
            list.appendChild(head);
            if (!lines.length) {
                var empty = document.createElement('div');
                empty.className = 'mg-compose-empty';
                empty.textContent = '（此侧在该冲突块内没有内容）';
                list.appendChild(empty);
                return;
            }
            for (var i = 0; i < lines.length; i++) {
                addRow(side, lines[i], i);
            }
        }

        addGroup('我的修改（本地）', 'local', block.localLines || []);
        addGroup('远端最新（他人已提交）', 'remote', block.remoteLines || []);

        var footer = document.createElement('div');
        footer.className = 'mg-dlg-footer';
        var hint = document.createElement('div');
        hint.className = 'mg-dlg-hint';
        hint.style.marginRight = 'auto';
        hint.textContent = '都不勾选则清空该冲突块；恢复基线请取消后使用“采用基线”';
        footer.appendChild(hint);
        var cancelBtn = makeDialogBtn('取消', false);
        var applyBtn = makeDialogBtn('应用组合', true);
        footer.appendChild(cancelBtn);
        footer.appendChild(applyBtn);
        box.appendChild(footer);

        function close() {
            document.removeEventListener('keydown', onKey);
            if (mask.parentElement) {
                mask.parentElement.removeChild(mask);
            }
            if (box.parentElement) {
                box.parentElement.removeChild(box);
            }
            conflictComposerOpen = false;
            conflictComposerCloser = null;
        }
        function onKey(e) {
            if (e.key === 'Escape') {
                close();
            }
        }
        cancelBtn.onclick = close;
        applyBtn.onclick = function () {
            var localPicked = [];
            var remotePicked = [];
            var pick = { local: [], remote: [] };
            for (var i = 0; i < pickRows.length; i++) {
                var item = pickRows[i];
                var checked = !!item.cb.checked;
                pick[item.side].push(checked);
                if (checked) {
                    if (item.side === 'local') {
                        localPicked.push(item.text);
                    } else {
                        remotePicked.push(item.text);
                    }
                }
            }
            close();
            onApply(localPicked.concat(remotePicked), pick);
        };
        document.addEventListener('keydown', onKey);
        overlayHost.appendChild(mask);
        overlayHost.appendChild(box);
        conflictComposerOpen = true;
        conflictComposerCloser = close;
    }

    // 构造保存冲突时远端接口信息（名称/路径/方法）；旧版后端未返回 path/method 时回退到基线值
    function conflictRemoteMeta(info, fallback) {
        var remote = info && info.remote ? info.remote : {};
        var fb = fallback || {};
        return {
            name: remote.name != null ? String(remote.name)
                : (info && info.name != null ? String(info.name) : (fb.name != null ? String(fb.name) : '')),
            path: remote.path != null ? String(remote.path) : (fb.path != null ? String(fb.path) : ''),
            method: remote.method != null ? String(remote.method) : (fb.method != null ? String(fb.method) : '')
        };
    }

    // 接口信息（名称/路径/方法）差异提示条：脚本三栏一致但元信息不同时展示，避免面板看起来“完全相同”
    function buildMetaDiffBar(entry) {
        entry.useRemoteMeta = false;
        if (entry.gitMerge) {
            return null;
        }
        var local = entry.localMeta || {};
        var remote = entry.remoteMeta || {};
        var base = entry.baseMeta || null;
        var fields = [
            { key: 'name', label: '名称' },
            { key: 'path', label: '路径' },
            { key: 'method', label: '方法' }
        ];
        var diffs = [];
        for (var i = 0; i < fields.length; i++) {
            var f = fields[i];
            var lv = local[f.key] != null ? String(local[f.key]) : '';
            var rv = remote[f.key] != null ? String(remote[f.key]) : '';
            if (lv !== rv) {
                diffs.push({
                    label: f.label,
                    base: base && base[f.key] != null ? String(base[f.key]) : null,
                    local: lv,
                    remote: rv
                });
            }
        }
        if (diffs.length === 0) {
            return null;
        }
        var bar = document.createElement('div');
        bar.style.cssText = 'flex-shrink:0;margin-bottom:8px;padding:8px 10px;border-radius:4px;'
            + 'background:rgba(230,162,60,0.14);border:1px solid rgba(230,162,60,0.45);font-size:12px;line-height:1.7;';
        var head = document.createElement('div');
        head.style.cssText = 'font-weight:600;margin-bottom:2px;';
        head.textContent = '接口信息与远端最新不同（脚本内容之外还有 ' + diffs.length + ' 项差异）：';
        bar.appendChild(head);
        for (var j = 0; j < diffs.length; j++) {
            var d = diffs[j];
            var row = document.createElement('div');
            row.textContent = d.label + '：基线「' + (d.base == null ? '未知' : d.base) + '」→ 我的修改「' + d.local
                + '」，远端最新「' + d.remote + '」';
            bar.appendChild(row);
        }
        var useLabel = document.createElement('label');
        useLabel.style.cssText = 'display:inline-flex;align-items:center;gap:4px;margin-top:4px;cursor:pointer;user-select:none;';
        var cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.checked = false;
        cb.onchange = function () {
            entry.useRemoteMeta = !!cb.checked;
        };
        var span = document.createElement('span');
        span.textContent = '保存时采用远端的接口信息（保留他人对名称/路径/方法的修改）';
        useLabel.appendChild(cb);
        useLabel.appendChild(span);
        bar.appendChild(useLabel);
        return { el: bar, count: diffs.length };
    }

    // 构建单个冲突文件的主视图（三栏差异 + 合并编辑区 + 当前文件操作按钮）
    function buildConflictMain(entry, actions) {
        var isGitMerge = !!entry.gitMerge;
        var baseScript = entry.baseScript || '';
        var localScript = entry.localScript || '';
        var remoteScript = entry.remoteScript || '';
        var localDiff = computeDiff(baseScript, localScript);
        var remoteDiff = computeDiff(baseScript, remoteScript);
        // 三方合并：未冲突的改动自动合入，真正冲突的块默认保留本地，可逐块切换本地/远端/都保留/自由组合（逐行混选）
        var model = buildMergeBlocks(baseScript, localDiff, remoteDiff);
        var baseLines = model.baseLines;
        var blocks = model.blocks;
        if (!entry.mergeDirty || entry.mergeText == null) {
            entry.mergeText = buildMergeText(baseLines, blocks);
            entry.mergeDirty = false;
        }
        entry.blocks = blocks;

        var main = document.createElement('div');
        main.className = 'mg-conflict-main-inner';
        main.style.cssText = 'display:flex;flex-direction:column;flex:1;min-height:0;min-width:0;';

        var header = document.createElement('div');
        header.style.cssText = 'flex-shrink:0;margin-bottom:8px;';
        var title = document.createElement('div');
        title.className = 'mg-dlg-title';
        title.textContent = (isGitMerge ? (entry.autoMerged ? '自动合并待确认：' : '合并冲突：') : '保存冲突：') + (entry.interfacePath || entry.id);
        var sub = document.createElement('div');
        var by = entry.latestUpdateBy ? '，最后修改人：' + entry.latestUpdateBy : '';
        var time = entry.latestUpdateTime ? '，时间：' + entry.latestUpdateTime : '';
        sub.className = 'mg-dlg-sub';
        if (isGitMerge && entry.autoMerged) {
            sub.textContent = '本地提交与远端更新都修改了该文件，但修改位置不重叠，已自动合并两边内容（无文本冲突）。请核对下方合并结果后点击“确认合并结果并提交”；如需只保留其中一侧，可分别点击“采用本地”或“采用远端”'
                + (entry.localDeleted ? '；注意：本地已删除该文件' : '')
                + (entry.remoteDeleted ? '；注意：远端已删除该文件' : '') + '。';
        } else if (isGitMerge) {
            sub.textContent = '本地提交与远端更新同时修改了该文件，需要合并两边内容。未冲突的改动已自动合并；冲突块可在右侧逐块选择或直接编辑下方合并结果'
                + (entry.localDeleted ? '；注意：本地已删除该文件' : '')
                + (entry.remoteDeleted ? '；注意：远端已删除该文件' : '') + '。';
        } else {
            sub.textContent = '该接口已被他人修改，你的保存未生效。未冲突的改动已自动合并；冲突块可在右侧逐块选择或直接编辑下方合并结果'
                + by + time + '。';
        }
        header.appendChild(title);
        header.appendChild(sub);
        main.appendChild(header);

        var metaBar = buildMetaDiffBar(entry);
        var metaDiffCount = metaBar ? metaBar.count : 0;
        if (metaBar) {
            main.appendChild(metaBar.el);
        }

        var cols = document.createElement('div');
        cols.style.cssText = 'flex:1;min-height:0;display:flex;gap:8px;';
        cols.appendChild(buildDiffColumn('基线版本（打开时）', '共 ' + baseLines.length + ' 行', null, baseLines, null, null));
        cols.appendChild(buildDiffColumn('我的修改（本地）', '较基线 +' + localDiff.added + ' / -' + localDiff.removed + ' 行', localDiff, null, resolveHunkActions, model.localHunks));
        cols.appendChild(buildDiffColumn('远端最新（他人已提交）', '较基线 +' + remoteDiff.added + ' / -' + remoteDiff.removed + ' 行', remoteDiff, null, resolveHunkActions, model.remoteHunks));
        main.appendChild(cols);

        var mergeArea = document.createElement('div');
        mergeArea.className = 'mg-dlg-merge';
        var mergeBar = document.createElement('div');
        mergeBar.className = 'mg-dlg-merge-bar';
        var mergeTitle = document.createElement('span');
        mergeTitle.className = 'mg-dlg-title';
        mergeTitle.style.fontSize = '13px';
        mergeTitle.textContent = '合并结果（可编辑）';
        mergeBar.appendChild(mergeTitle);
        var mergeTip = document.createElement('span');
        mergeTip.className = 'mg-dlg-hint';
        mergeTip.style.marginRight = 'auto';
        mergeBar.appendChild(mergeTip);
        var allLocalBtn = makeDialogBtn('全部用本地', false);
        allLocalBtn.title = '所有冲突块采用本地修改';
        var allRemoteBtn = makeDialogBtn('全部用远端', false);
        allRemoteBtn.title = '所有冲突块采用远端最新';
        var allBothBtn = makeDialogBtn('都保留', false);
        allBothBtn.title = '所有冲突块同时保留本地与远端代码（本地在前）';
        var allBaseBtn = makeDialogBtn('采用基线', false);
        allBaseBtn.title = '所有冲突块恢复为基线内容';
        mergeBar.appendChild(allLocalBtn);
        mergeBar.appendChild(allRemoteBtn);
        mergeBar.appendChild(allBothBtn);
        mergeBar.appendChild(allBaseBtn);
        mergeArea.appendChild(mergeBar);
        var mergeWrap = document.createElement('div');
        mergeWrap.className = 'mg-dlg-editor-wrap';
        var mergeGutter = document.createElement('div');
        mergeGutter.className = 'mg-dlg-editor-gutter';
        var mergeEditor = document.createElement('textarea');
        mergeEditor.className = 'mg-dlg-editor';
        mergeEditor.spellcheck = false;
        mergeEditor.setAttribute('wrap', 'off');
        mergeEditor.value = entry.mergeText != null ? entry.mergeText : buildMergeText(baseLines, blocks);
        mergeWrap.appendChild(mergeGutter);
        mergeWrap.appendChild(mergeEditor);
        mergeArea.appendChild(mergeWrap);
        main.appendChild(mergeArea);

        function updateMergeGutter() {
            var lineCount = normalizedLines(mergeEditor.value).length;
            var nums = [];
            for (var ln = 1; ln <= lineCount; ln++) {
                nums.push(ln);
            }
            mergeGutter.textContent = nums.join('\n');
            mergeGutter.scrollTop = mergeEditor.scrollTop;
        }

        // 按当前各合并块的选择重新生成合并结果（覆盖手工编辑内容）
        function applyBlocks() {
            var text = buildMergeText(baseLines, blocks);
            mergeEditor.value = text;
            entry.mergeText = text;
            entry.mergeDirty = false;
            entry.blocks = blocks;
            updateMergeGutter();
            refreshBlockButtons();
            updateMergeSummary();
        }

        // 点击冲突块按钮会按当前块状态重新生成合并结果；若用户已手工编辑结果则先确认，避免静默覆盖手动修改
        function selectBlock(block, state) {
            if (!block.conflict) {
                return;
            }
            if (entry.mergeDirty) {
                showConfirmDialog('重新选择将覆盖手动编辑的合并结果，继续？', function () {
                    block.state = state;
                    applyBlocks();
                });
                return;
            }
            block.state = state;
            applyBlocks();
        }

        function doSetAllConflictState(state) {
            for (var i = 0; i < blocks.length; i++) {
                if (blocks[i].conflict) {
                    blocks[i].state = state;
                }
            }
            applyBlocks();
        }

        function setAllConflictState(state) {
            if (entry.resolving || conflictBatchRunning) {
                return;
            }
            if (entry.mergeDirty) {
                showConfirmDialog('切换所有冲突块将覆盖手动编辑的合并结果，继续？', function () {
                    doSetAllConflictState(state);
                });
                return;
            }
            doSetAllConflictState(state);
        }

        // 打开冲突块“自由组合”行级挑选弹窗：可同时勾选本地与远端的代码行一起组成该块结果
        function openComposer(block) {
            if (entry.resolving || conflictBatchRunning) {
                return;
            }
            openConflictBlockComposer(block, function (customLines, pick) {
                function applyCustom() {
                    block.customLines = customLines;
                    block.customPick = pick;
                    block.state = 'custom';
                    applyBlocks();
                }
                if (entry.mergeDirty) {
                    showConfirmDialog('应用组合将覆盖手动编辑的合并结果，继续？', applyCustom);
                    return;
                }
                applyCustom();
            });
        }

        function refreshBlockButtons() {
            for (var i = 0; i < blocks.length; i++) {
                var b = blocks[i];
                if (!b.conflict) {
                    continue;
                }
                for (var j = 0; j < b.buttons.length; j++) {
                    var item = b.buttons[j];
                    item.el.className = 'mg-dlg-apply' + (b.state === item.state ? ' mg-dlg-apply-active' : '');
                }
            }
        }

        function updateMergeSummary() {
            var conflictCount = 0;
            var localCount = 0;
            var remoteCount = 0;
            var bothCount = 0;
            var customCount = 0;
            var baseCount = 0;
            var autoCount = 0;
            for (var i = 0; i < blocks.length; i++) {
                var b = blocks[i];
                if (!b.conflict) {
                    autoCount++;
                    continue;
                }
                conflictCount++;
                if (b.state === 'remote') {
                    remoteCount++;
                } else if (b.state === 'both') {
                    bothCount++;
                } else if (b.state === 'custom') {
                    customCount++;
                } else if (b.state === 'base') {
                    baseCount++;
                } else {
                    localCount++;
                }
            }
            if (conflictCount === 0) {
                if (autoCount > 0) {
                    mergeTip.textContent = '没有冲突块，未冲突的修改（' + autoCount + ' 处）已自动合并到结果中';
                } else if (metaDiffCount > 0) {
                    mergeTip.textContent = '脚本内容一致，差异仅在接口信息（名称/路径/方法），请确认上方接口信息采用哪一侧';
                } else {
                    mergeTip.textContent = '本地内容与远端最新完全一致，点击“应用合并结果并保存”即可同步版本';
                }
            } else {
                mergeTip.textContent = '冲突块 ' + conflictCount + ' 个：本地 ' + localCount + ' / 远端 ' + remoteCount
                    + (bothCount ? ' / 都保留 ' + bothCount : '')
                    + (customCount ? ' / 自由组合 ' + customCount : '')
                    + (baseCount ? ' / 基线 ' + baseCount : '')
                    + '；未冲突改动 ' + autoCount + ' 处已自动合并（可逐块切换）';
            }
        }

        // 差异块右侧操作按钮：冲突块可逐块选择采用本地/远端、都保留或自由组合（逐行混选）；非冲突块显示已自动合并
        function resolveHunkActions(hunk) {
            var block = hunk.__block;
            if (!block) {
                return null;
            }
            if (!block.conflict) {
                var done = document.createElement('span');
                done.className = 'mg-dlg-apply mg-dlg-apply-auto';
                done.textContent = '已自动合并';
                done.title = '未与另一侧冲突，已自动合并到下方结果';
                return [done];
            }
            var side = hunk.__side;
            var els = [];
            var pickBtn = document.createElement('button');
            pickBtn.type = 'button';
            pickBtn.className = 'mg-dlg-apply';
            pickBtn.textContent = side === 'local' ? '采用本地' : '采用远端';
            pickBtn.title = side === 'local'
                ? '采用本地修改'
                : '采用远端最新';
            pickBtn.onclick = function () {
                if (entry.resolving || conflictBatchRunning) {
                    return;
                }
                selectBlock(block, side);
            };
            block.buttons.push({ state: side, el: pickBtn });
            els.push(pickBtn);
            var bothBtn = document.createElement('button');
            bothBtn.type = 'button';
            bothBtn.className = 'mg-dlg-apply';
            bothBtn.textContent = '都保留';
            bothBtn.title = '同时保留本地与远端代码（相同行只保留一次，本地在前）';
            bothBtn.onclick = function () {
                if (entry.resolving || conflictBatchRunning) {
                    return;
                }
                selectBlock(block, 'both');
            };
            block.buttons.push({ state: 'both', el: bothBtn });
            els.push(bothBtn);
            var composeBtn = document.createElement('button');
            composeBtn.type = 'button';
            composeBtn.className = 'mg-dlg-apply';
            composeBtn.textContent = '自由组合';
            composeBtn.title = '逐行勾选本地与远端代码组成该冲突块';
            composeBtn.onclick = function () {
                if (entry.resolving || conflictBatchRunning) {
                    return;
                }
                openComposer(block);
            };
            block.buttons.push({ state: 'custom', el: composeBtn });
            els.push(composeBtn);
            return els;
        }

        mergeEditor.addEventListener('input', function () {
            entry.mergeText = mergeEditor.value;
            entry.mergeDirty = true;
            updateMergeGutter();
            mergeTip.textContent = '已手动编辑合并结果：保存时以编辑框内容为准（切换冲突块会先确认）';
        });
        mergeEditor.addEventListener('scroll', function () {
            mergeGutter.scrollTop = mergeEditor.scrollTop;
        });
        updateMergeGutter();
        refreshBlockButtons();
        updateMergeSummary();
        allLocalBtn.onclick = function () { setAllConflictState('local'); };
        allRemoteBtn.onclick = function () { setAllConflictState('remote'); };
        allBothBtn.onclick = function () { setAllConflictState('both'); };
        allBaseBtn.onclick = function () { setAllConflictState('base'); };

        var footer = document.createElement('div');
        footer.className = 'mg-dlg-footer';
        var hint = document.createElement('div');
        hint.textContent = '请选择处理方式：';
        hint.className = 'mg-dlg-hint';
        hint.style.marginRight = 'auto';
        footer.appendChild(hint);

        var cancelBtn = makeDialogBtn('取消', false);
        cancelBtn.onclick = function () { actions.cancel(); };
        // 选项1：保留我的修改并覆盖（二次确认；合并冲突时为采用本地提交版本）
        var keepBtn = makeDialogBtn(isGitMerge ? '采用本地（我的提交）' : '保留我的修改并覆盖', false, true);
        keepBtn.onclick = function () {
            if (entry.resolving || conflictBatchRunning) {
                return;
            }
            if (isGitMerge) {
                showConfirmDialog('将采用本地提交的版本作为该文件的合并结果并推送到远端，继续？', function () {
                    if (conflictBatchRunning || entry.resolving) {
                        return;
                    }
                    actions.resolveGit(entry, { deleted: !!entry.localDeleted, content: entry.localDeleted ? '' : entry.localScript });
                });
                return;
            }
            showConfirmDialog('将覆盖他人已提交的变更且无法自动恢复，继续？', function () {
                if (conflictBatchRunning) {
                    return;
                }
                setBusy(true);
                replayForceSaveRequest(entry).then(function (data) {
                    if (data && data.code === 1) {
                        updateOpenVersionAfterForceSave(entry);
                        actions.resolve(entry, false, '已覆盖保存');
                        return;
                    }
                    setBusy(false);
                    showToast((data && data.message) ? data.message : '覆盖保存失败', true);
                }).catch(function (err) {
                    setBusy(false);
                    showToast('覆盖保存请求失败：' + err.message, true);
                });
            });
        };
        // 选项2：放弃我的修改，加载最新（二次确认；合并冲突时为采用远端版本）
        var discardBtn = makeDialogBtn(isGitMerge ? '采用远端（他人更新）' : '放弃我的修改，加载最新', false);
        discardBtn.onclick = function () {
            if (entry.resolving || conflictBatchRunning) {
                return;
            }
            if (isGitMerge) {
                showConfirmDialog('将采用远端更新的版本作为该文件的合并结果并推送到远端，继续？', function () {
                    if (conflictBatchRunning || entry.resolving) {
                        return;
                    }
                    actions.resolveGit(entry, { deleted: !!entry.remoteDeleted, content: entry.remoteDeleted ? '' : entry.remoteScript });
                });
                return;
            }
            showConfirmDialog('未保存的修改将丢失，放弃并加载最新？', function () {
                if (conflictBatchRunning) {
                    return;
                }
                actions.resolve(entry, true, '已放弃本地修改');
            });
        };
        // 选项3：应用合并结果并保存（手动合并；合并冲突时为应用合并结果并提交推送）
        var mergeBtnText = isGitMerge
            ? (entry.autoMerged ? '确认合并结果并提交' : '应用合并结果并提交')
            : '应用合并结果并保存';
        var mergeBtn = makeDialogBtn(mergeBtnText, true);
        mergeBtn.onclick = function () {
            if (entry.resolving || conflictBatchRunning) {
                return;
            }
            if (isGitMerge) {
                entry.mergeText = mergeEditor.value;
                actions.resolveGit(entry, { deleted: false, content: mergeEditor.value });
                return;
            }
            var merged = mergeEditor.value;
            entry.mergeText = merged;
            var entityCopy = {};
            for (var key in entry.entity) {
                if (Object.prototype.hasOwnProperty.call(entry.entity, key)) {
                    entityCopy[key] = entry.entity[key];
                }
            }
            entityCopy.id = entry.id;
            entityCopy.script = merged;
            if (entry.useRemoteMeta && entry.remoteMeta) {
                if (entry.remoteMeta.name != null) {
                    entityCopy.name = entry.remoteMeta.name;
                }
                if (entry.remoteMeta.path != null) {
                    entityCopy.path = entry.remoteMeta.path;
                }
                if (entry.remoteMeta.method != null) {
                    entityCopy.method = entry.remoteMeta.method;
                }
            }
            var payload;
            try {
                payload = encodeSaveBody(entityCopy);
            } catch (e) {
                showToast('构造合并保存请求失败：' + e.message, true);
                return;
            }
            // 以冲突时的最新版本作为基线：若期间远端又更新，会再次触发冲突而不是静默覆盖
            var headers = buildSaveHeadersForReplay(entry.headers, entry.latestVersion, false);
            setBusy(true);
            fetch(entry.url, { method: 'POST', headers: headers, body: payload }).then(function (resp) {
                return resp.json();
            }).then(function (data) {
                if (data && data.code === 1) {
                    rememberOpenVersion(entityCopy);
                    actions.resolve(entry, true, '已保存合并结果');
                    return;
                }
                if (data && data.code === 409 && data.data) {
                    // 保存期间远端又有新提交：按最新内容刷新当前冲突文件，不关闭面板
                    actions.reConflict(entry, data.data, entityCopy, payload, headers);
                    return;
                }
                setBusy(false);
                showToast((data && data.message) ? data.message : '合并结果保存失败', true);
            }).catch(function (err) {
                setBusy(false);
                showToast('合并结果保存请求失败：' + err.message, true);
            });
        };
        footer.appendChild(cancelBtn);
        footer.appendChild(keepBtn);
        footer.appendChild(discardBtn);
        footer.appendChild(mergeBtn);
        main.appendChild(footer);

        function setBusy(busy) {
            entry.resolving = busy;
            mergeEditor.disabled = busy;
            allLocalBtn.disabled = busy;
            allRemoteBtn.disabled = busy;
            allBothBtn.disabled = busy;
            allBaseBtn.disabled = busy;
            keepBtn.disabled = busy;
            discardBtn.disabled = busy;
            mergeBtn.disabled = busy;
            for (var i = 0; i < blocks.length; i++) {
                var btns = blocks[i].buttons;
                for (var j = 0; j < btns.length; j++) {
                    btns[j].el.disabled = busy;
                }
            }
            mergeBtn.innerText = busy
                ? (isGitMerge ? '提交中...' : '保存中...')
                : mergeBtnText;
        }
        entry.setBusy = setBusy;
        return main;
    }

    // 冲突处理面板（参考 IDEA：左侧冲突文件列表 + 三栏对比 + 合并结果编辑区）：
    // 支持多个文件冲突排队逐个/批量解决；皮肤跟随编辑器（挂 .magic-editor 内并引用其 CSS 变量），不自动回滚/静默覆盖
    function showConflictPanel() {
        ensureOverlayStyle();
        var overlayHost = editorOverlayHost();

        var mask = document.createElement('div');
        mask.className = 'mg-dlg-mask';
        var box = document.createElement('div');
        box.className = 'mg-dlg-box mg-conflict-panel';
        box.style.cssText = 'width:96vw;height:92vh;';

        // 左侧冲突文件列表（IDEA 风格）：多个文件冲突时可切换、逐个或批量解决
        var layout = document.createElement('div');
        layout.className = 'mg-conflict-layout';
        var side = document.createElement('div');
        side.className = 'mg-conflict-side';
        var sideTitle = document.createElement('div');
        sideTitle.className = 'mg-conflict-side-title';
        sideTitle.textContent = '冲突文件（0 个待解决）';
        side.appendChild(sideTitle);
        var listEl = document.createElement('div');
        listEl.className = 'mg-conflict-list';
        side.appendChild(listEl);
        var batchBar = document.createElement('div');
        batchBar.className = 'mg-conflict-batch';
        var keepAllBtn = makeDialogBtn('全部保留本地', false, true);
        keepAllBtn.title = '用所有冲突文件的本地修改覆盖远端（需二次确认）';
        var discardAllBtn = makeDialogBtn('全部采用远端', false);
        discardAllBtn.title = '放弃所有冲突文件的本地修改并加载远端最新（需二次确认）';
        batchBar.appendChild(keepAllBtn);
        batchBar.appendChild(discardAllBtn);
        side.appendChild(batchBar);
        layout.appendChild(side);

        var mainWrap = document.createElement('div');
        mainWrap.className = 'mg-conflict-main';
        layout.appendChild(mainWrap);
        box.appendChild(layout);

        var activeId = null;
        var closed = false;
        var reloadNeeded = false;
        var reloadIds = [];
        var api = null;

        function collectReloadId(id) {
            // 合并冲突条目使用内部 id（git-merge:路径），不作为编辑器刷新后恢复的标签 id
            if (id == null || String(id).indexOf('git-merge:') === 0) {
                return;
            }
            if (reloadIds.indexOf(id) === -1) {
                reloadIds.push(id);
            }
        }
        for (var initIdx = 0; initIdx < conflictQueue.length; initIdx++) {
            collectReloadId(conflictQueue[initIdx].id);
        }

        function updateSideItemText(entry) {
            if (!entry.sideItem) {
                return;
            }
            entry.sideItem.title = entry.interfacePath || entry.id;
            entry.sideTitleEl.textContent = entry.interfacePath || entry.id;
            var parts = [];
            if (entry.method) {
                parts.push(entry.method);
            }
            if (entry.name) {
                parts.push(entry.name);
            }
            if (entry.autoMerged) {
                parts.push('自动合并待确认');
            }
            entry.sideSubEl.textContent = parts.length ? parts.join(' · ') : '待解决冲突';
        }

        function ensureSideItem(entry) {
            if (entry.sideItem) {
                updateSideItemText(entry);
                return;
            }
            var item = document.createElement('div');
            item.className = 'mg-conflict-item';
            var titleEl = document.createElement('div');
            titleEl.className = 'mg-conflict-item-title';
            var subEl = document.createElement('div');
            subEl.className = 'mg-conflict-item-sub';
            item.appendChild(titleEl);
            item.appendChild(subEl);
            item.onclick = function () {
                if (conflictBatchRunning || !conflictEntryMap[entry.id]) {
                    return;
                }
                activate(entry.id);
            };
            entry.sideItem = item;
            entry.sideTitleEl = titleEl;
            entry.sideSubEl = subEl;
            updateSideItemText(entry);
        }

        function refreshSidebar() {
            listEl.innerHTML = '';
            var autoCount = 0;
            for (var i = 0; i < conflictQueue.length; i++) {
                var e = conflictQueue[i];
                if (e.autoMerged) {
                    autoCount++;
                }
                ensureSideItem(e);
                e.sideItem.className = 'mg-conflict-item' + (e.id === activeId ? ' mg-conflict-active' : '');
                listEl.appendChild(e.sideItem);
            }
            sideTitle.textContent = autoCount > 0
                ? '冲突文件（' + conflictQueue.length + ' 个待处理，含 ' + autoCount + ' 个自动合并待确认）'
                : '冲突文件（' + conflictQueue.length + ' 个待解决）';
            var disabled = conflictQueue.length === 0 || conflictBatchRunning;
            keepAllBtn.disabled = disabled;
            discardAllBtn.disabled = disabled;
        }

        function activate(id) {
            var entry = conflictEntryMap[id];
            if (!entry) {
                if (conflictQueue.length === 0) {
                    return;
                }
                entry = conflictQueue[0];
            }
            activeId = entry.id;
            if (!entry.mainEl) {
                entry.mainEl = buildConflictMain(entry, actions);
                mainWrap.appendChild(entry.mainEl);
            }
            for (var i = 0; i < conflictQueue.length; i++) {
                var e = conflictQueue[i];
                if (e.mainEl && e !== entry) {
                    e.mainEl.style.display = 'none';
                }
            }
            entry.mainEl.style.display = 'flex';
            refreshSidebar();
        }

        function removeEntryQuiet(entry) {
            var idx = conflictQueue.indexOf(entry);
            if (idx !== -1) {
                conflictQueue.splice(idx, 1);
            }
            if (conflictEntryMap[entry.id] === entry) {
                delete conflictEntryMap[entry.id];
            }
            if (entry.mainEl && entry.mainEl.parentElement) {
                entry.mainEl.parentElement.removeChild(entry.mainEl);
            }
            if (entry.sideItem && entry.sideItem.parentElement) {
                entry.sideItem.parentElement.removeChild(entry.sideItem);
            }
        }

        function finishPanel(failedText) {
            hideBusy();
            if (closed) {
                if (failedText) {
                    showToast(failedText, true);
                }
                return;
            }
            closed = true;
            if (conflictComposerCloser) {
                conflictComposerCloser();
            }
            document.removeEventListener('keydown', onKey);
            if (mask.parentElement) {
                mask.parentElement.removeChild(mask);
            }
            if (box.parentElement) {
                box.parentElement.removeChild(box);
            }
            conflictPanelApi = null;
            conflictBatchRunning = false;
            conflictQueue.length = 0;
            conflictEntryMap = {};
            if (failedText) {
                showToast(failedText, true);
                return;
            }
            if (reloadNeeded) {
                notifyAndReload('冲突已全部处理，正在刷新编辑器...', reloadIds);
            } else {
                showToast('冲突已全部处理', false);
            }
        }

        function closePanelWithoutResolve() {
            if (closed) {
                return;
            }
            closed = true;
            if (conflictComposerCloser) {
                conflictComposerCloser();
            }
            document.removeEventListener('keydown', onKey);
            if (mask.parentElement) {
                mask.parentElement.removeChild(mask);
            }
            if (box.parentElement) {
                box.parentElement.removeChild(box);
            }
            conflictPanelApi = null;
            conflictBatchRunning = false;
            conflictQueue.length = 0;
            conflictEntryMap = {};
            // 取消关闭时丢弃未提交的合并冲突解决结果（本地提交与远端更新均保留，可重新拉取再次进入面板）
            gitMergeContext = null;
            gitMergeResolutions = [];
            showToast('已关闭冲突处理，未解决的修改仍保留', false);
        }

        function onCancel() {
            if (conflictBatchRunning || closed) {
                return;
            }
            if (conflictQueue.length > 1) {
                showConfirmDialog('还有 ' + conflictQueue.length + ' 个冲突文件未处理，关闭后修改不会保存，继续？',
                    closePanelWithoutResolve);
            } else {
                closePanelWithoutResolve();
            }
        }

        function resolveEntry(entry, markReload, successMessage) {
            if (closed || conflictEntryMap[entry.id] !== entry) {
                return;
            }
            if (markReload) {
                reloadNeeded = true;
                collectReloadId(entry.id);
            }
            removeEntryQuiet(entry);
            if (conflictQueue.length === 0) {
                if (gitMergeResolutions.length > 0 && gitMergeContext) {
                    submitGitMergeResolutions();
                } else {
                    finishPanel();
                }
                return;
            }
            if (activeId === entry.id || !conflictEntryMap[activeId]) {
                activeId = null;
            }
            if (activeId) {
                activate(activeId);
            } else {
                activate(conflictQueue[0].id);
            }
            refreshSidebar();
            if (successMessage) {
                showToast(successMessage + '，剩余 ' + conflictQueue.length + ' 个冲突文件', false);
            }
        }

        // 收集合并冲突文件的选择结果（逐个追加，全部收集完后统一提交后端合并推送）
        function collectGitResolution(entry, resolution) {
            entry.resolution = resolution;
            gitMergeResolutions.push({
                path: entry.filePath,
                content: resolution.deleted ? '' : (resolution.content || ''),
                deleted: !!resolution.deleted
            });
            if (entry.reloadId) {
                collectReloadId(entry.reloadId);
            }
            removeEntryQuiet(entry);
        }

        // 解决单个合并冲突文件：队列全部解决后提交后端合并推送，否则继续处理下一个
        function resolveGitEntry(entry, resolution) {
            if (closed || conflictEntryMap[entry.id] !== entry) {
                return;
            }
            collectGitResolution(entry, resolution);
            if (conflictQueue.length === 0) {
                submitGitMergeResolutions();
                return;
            }
            if (activeId === entry.id || !conflictEntryMap[activeId]) {
                activeId = null;
            }
            if (activeId) {
                activate(activeId);
            } else {
                activate(conflictQueue[0].id);
            }
            refreshSidebar();
            showToast('已选择处理方式，剩余 ' + conflictQueue.length + ' 个冲突文件', false);
        }

        // 用最新冲突数据重新填充冲突队列（解决期间远端又有新提交导致冲突变化时）
        function refillGitConflictEntries(conflict) {
            var newEntries = buildGitMergeEntries(conflict);
            for (var i = 0; i < newEntries.length; i++) {
                var e = newEntries[i];
                conflictQueue.push(e);
                conflictEntryMap[e.id] = e;
                collectReloadId(e.reloadId);
            }
            activeId = null;
            refreshSidebar();
            if (conflictQueue.length > 0) {
                activate(conflictQueue[0].id);
            }
        }

        // 提交全部合并冲突解决结果：后端重新合并、生成合并提交并推送
        function submitGitMergeResolutions() {
            if (closed) {
                return;
            }
            var ctx = gitMergeContext || {};
            showBusy('正在合并并推送...');
            fetch('../git-sync/resolve-merge', {
                method: 'POST',
                headers: {
                    'Magic-Token': getMagicToken(),
                    'Content-Type': 'application/json;charset=UTF-8'
                },
                body: JSON.stringify({
                    message: ctx.message || '解决冲突并合并远端更新',
                    resolutions: gitMergeResolutions.slice()
                })
            }).then(function (resp) {
                return resp.json();
            }).then(function (data) {
                if (data && data.code === 200) {
                    gitMergeContext = null;
                    gitMergeResolutions = [];
                    reloadNeeded = true;
                    finishPanel();
                    return;
                }
                if (data && data.code === 409 && data.data && data.data.conflict) {
                    // 远端又有新提交导致冲突变化：按最新冲突重新展示，让用户重新解决
                    var newConflict = data.data.conflict;
                    gitMergeContext = {
                        remoteBranch: newConflict.remoteBranch || '',
                        localCommit: newConflict.localCommit || '',
                        remoteCommit: newConflict.remoteCommit || '',
                        afterLocalCommit: !!newConflict.afterLocalCommit,
                        message: newConflict.commitMessage || '解决冲突并合并远端更新'
                    };
                    gitMergeResolutions = [];
                    hideBusy();
                    if (closed) {
                        handleMergeConflict(newConflict, data.message);
                        return;
                    }
                    refillGitConflictEntries(newConflict);
                    showToast(data.message || '远端又有新提交，请按最新内容重新解决冲突', true);
                    return;
                }
                gitMergeContext = null;
                gitMergeResolutions = [];
                finishPanel((data && data.message) ? data.message : '解决冲突并提交失败，请重试');
            }).catch(function (err) {
                gitMergeContext = null;
                gitMergeResolutions = [];
                finishPanel('提交合并结果失败：' + err.message);
            });
        }

        function reConflict(entry, info, mergedEntity, payload, headers) {
            if (closed || conflictEntryMap[entry.id] !== entry) {
                return;
            }
            entry.baseScript = entry.remoteScript;
            entry.baseMeta = entry.remoteMeta || entry.baseMeta || null;
            entry.remoteMeta = conflictRemoteMeta(info, entry.localMeta);
            entry.localMeta = versionMetaOf(mergedEntity);
            entry.baseVersion = info.baseVersion || entry.latestVersion;
            entry.latestVersion = info.latestVersion;
            entry.latestUpdateBy = info.latestUpdateBy;
            entry.latestUpdateTime = info.latestUpdateTime;
            entry.remoteScript = info.remote && info.remote.script != null ? String(info.remote.script) : entry.remoteScript;
            entry.localScript = mergedEntity.script != null ? String(mergedEntity.script) : entry.localScript;
            entry.mergeText = entry.localScript;
            entry.mergeDirty = false;
            entry.entity = mergedEntity;
            entry.body = payload;
            entry.headers = headers;
            entry.resolving = false;
            if (info.name) {
                entry.name = info.name;
            }
            if (info.method) {
                entry.method = info.method;
            }
            entry.interfacePath = info.interfacePath || entry.interfacePath;
            if (entry.mainEl && entry.mainEl.parentElement) {
                entry.mainEl.parentElement.removeChild(entry.mainEl);
            }
            entry.mainEl = null;
            updateSideItemText(entry);
            if (activeId === entry.id) {
                activate(entry.id);
            } else {
                refreshSidebar();
            }
            showToast('远端又有新提交，请按最新内容重新合并', true);
        }

        function batchKeepLocal() {
            if (conflictBatchRunning || conflictQueue.length === 0) {
                return;
            }
            var list = conflictQueue.slice();
            var gitCount = 0;
            for (var t = 0; t < list.length; t++) {
                if (list[t].gitMerge) {
                    gitCount++;
                }
            }
            var saveCount = list.length - gitCount;
            var keepConfirmText;
            if (saveCount === 0) {
                keepConfirmText = '全部采用本地（我的提交）解决 ' + gitCount + ' 个冲突文件，并生成合并提交推送到远端，继续？';
            } else if (gitCount === 0) {
                keepConfirmText = '用本地修改覆盖远端最新（' + list.length + ' 个文件），且无法自动恢复，继续？';
            } else {
                keepConfirmText = '对 ' + saveCount + ' 个文件用本地修改覆盖远端，对 ' + gitCount + ' 个合并冲突文件采用本地提交，继续？';
            }
            showConfirmDialog(keepConfirmText, function () {
                if (closed) {
                    return;
                }
                conflictBatchRunning = true;
                for (var b = 0; b < conflictQueue.length; b++) {
                    if (conflictQueue[b].setBusy) {
                        conflictQueue[b].setBusy(true);
                    }
                }
                // 合并冲突条目：直接收集本地提交版本作为解决结果
                for (var g = list.length - 1; g >= 0; g--) {
                    var gentry = list[g];
                    if (gentry.gitMerge && conflictEntryMap[gentry.id] === gentry) {
                        collectGitResolution(gentry, { deleted: !!gentry.localDeleted, content: gentry.localDeleted ? '' : gentry.localScript });
                    }
                }
                refreshSidebar();
                var i = 0;
                var okCount = 0;
                var failCount = 0;
                function step() {
                    if (closed) {
                        conflictBatchRunning = false;
                        return;
                    }
                    if (i >= list.length) {
                        conflictBatchRunning = false;
                        if (conflictQueue.length === 0) {
                            if (gitMergeResolutions.length > 0 && gitMergeContext) {
                                submitGitMergeResolutions();
                            } else {
                                finishPanel();
                            }
                            return;
                        }
                        refreshSidebar();
                        activate(conflictQueue[0].id);
                        showToast('已保存 ' + okCount + ' 个，失败 ' + failCount + ' 个，请重试', true);
                        return;
                    }
                    var entry = list[i++];
                    if (entry.gitMerge || conflictEntryMap[entry.id] !== entry) {
                        step();
                        return;
                    }
                    replayForceSaveRequest(entry).then(function (data) {
                        if (data && data.code === 1) {
                            updateOpenVersionAfterForceSave(entry);
                            okCount++;
                            removeEntryQuiet(entry);
                        } else {
                            failCount++;
                            if (entry.setBusy) {
                                entry.setBusy(false);
                            }
                        }
                        step();
                    }).catch(function () {
                        failCount++;
                        if (entry.setBusy) {
                            entry.setBusy(false);
                        }
                        step();
                    });
                }
                step();
            });
        }

        function batchDiscardAll() {
            if (conflictBatchRunning || conflictQueue.length === 0) {
                return;
            }
            var list = conflictQueue.slice();
            var hasGitMerge = false;
            for (var t = 0; t < list.length; t++) {
                if (list[t].gitMerge) {
                    hasGitMerge = true;
                    break;
                }
            }
            var discardConfirmText = hasGitMerge
                ? '全部采用远端（他人更新）处理 ' + list.length + ' 个冲突文件，并生成合并提交推送到远端？冲突文件的本地版本将被远端版本替代。'
                : '放弃 ' + conflictQueue.length + ' 个冲突文件的本地修改并加载远端最新？修改将丢失。';
            showConfirmDialog(discardConfirmText, function () {
                if (closed) {
                    return;
                }
                // 合并冲突条目：直接收集远端版本作为解决结果
                for (var g = list.length - 1; g >= 0; g--) {
                    var gentry = list[g];
                    if (gentry.gitMerge && conflictEntryMap[gentry.id] === gentry) {
                        collectGitResolution(gentry, { deleted: !!gentry.remoteDeleted, content: gentry.remoteDeleted ? '' : gentry.remoteScript });
                    }
                }
                var ids = reloadIds.slice();
                for (var i = 0; i < conflictQueue.length; i++) {
                    if (conflictQueue[i].gitMerge) {
                        continue;
                    }
                    if (ids.indexOf(conflictQueue[i].id) === -1) {
                        ids.push(conflictQueue[i].id);
                    }
                }
                reloadIds = ids;
                reloadNeeded = true;
                while (conflictQueue.length > 0) {
                    removeEntryQuiet(conflictQueue[0]);
                }
                if (gitMergeResolutions.length > 0 && gitMergeContext) {
                    submitGitMergeResolutions();
                } else {
                    finishPanel();
                }
            });
        }

        var actions = {
            resolve: resolveEntry,
            resolveGit: resolveGitEntry,
            reConflict: reConflict,
            cancel: onCancel
        };

        api = {
            add: function (entry) {
                collectReloadId(entry.id);
                ensureSideItem(entry);
                updateSideItemText(entry);
                refreshSidebar();
                if (!activeId || !conflictEntryMap[activeId]) {
                    activate(entry.id);
                }
            },
            refresh: function (entry) {
                updateSideItemText(entry);
                if (entry.mainEl && entry.mainEl.parentElement) {
                    entry.mainEl.parentElement.removeChild(entry.mainEl);
                }
                entry.mainEl = null;
                if (activeId === entry.id) {
                    activate(entry.id);
                } else {
                    refreshSidebar();
                }
            }
        };
        conflictPanelApi = api;

        keepAllBtn.onclick = batchKeepLocal;
        discardAllBtn.onclick = batchDiscardAll;

        for (var qi = 0; qi < conflictQueue.length; qi++) {
            ensureSideItem(conflictQueue[qi]);
        }
        refreshSidebar();
        if (conflictQueue.length > 0) {
            activate(conflictQueue[0].id);
        }

        function onKey(e) {
            if (e.key === 'Escape') {
                if (conflictComposerOpen) {
                    return;
                }
                onCancel();
            }
        }
        document.addEventListener('keydown', onKey);
        overlayHost.appendChild(mask);
        overlayHost.appendChild(box);
    }

    // 通用二次确认弹窗（onCancel 可选：点击“取消”时执行）
    function showConfirmDialog(message, onOk, onCancel) {
        ensureOverlayStyle();
        var overlayHost = editorOverlayHost();
        var mask = document.createElement('div');
        mask.className = 'mg-dlg-mask';
        var box = document.createElement('div');
        box.className = 'mg-dlg-box';
        box.style.cssText = 'width:380px;max-width:92vw;';
        var text = document.createElement('div');
        text.className = 'mg-dlg-text';
        text.textContent = message;
        box.appendChild(text);
        var footer = document.createElement('div');
        footer.className = 'mg-dlg-footer';
        var cancel = makeDialogBtn('取消', false);
        var ok = makeDialogBtn('确定', false, true);
        function close() {
            if (mask.parentElement) {
                mask.parentElement.removeChild(mask);
            }
            if (box.parentElement) {
                box.parentElement.removeChild(box);
            }
        }
        cancel.onclick = function () {
            close();
            if (onCancel) {
                onCancel();
            }
        };
        ok.onclick = function () {
            close();
            onOk();
        };
        footer.appendChild(cancel);
        footer.appendChild(ok);
        box.appendChild(footer);
        overlayHost.appendChild(mask);
        overlayHost.appendChild(box);
    }

    // 保存冲突入队：支持多个文件先后冲突时进入左侧冲突文件列表逐个/批量解决；
    // 同一接口在面板打开期间再次冲突则原位刷新，保留尚未应用的手工合并内容
    function handleSaveConflict(info, context) {
        var id = String(info.id);
        var baseEntry = openVersions[id];
        var localScript = context.entity && context.entity.script != null ? String(context.entity.script) : '';
        var remoteScript = info.remote && info.remote.script != null ? String(info.remote.script) : '';
        var localMeta = versionMetaOf(context.entity);
        var remoteMeta = conflictRemoteMeta(info, baseEntry && baseEntry.meta);
        var existing = conflictEntryMap[id];
        if (existing) {
            existing.baseVersion = info.baseVersion || existing.baseVersion;
            existing.latestVersion = info.latestVersion;
            existing.latestUpdateBy = info.latestUpdateBy;
            existing.latestUpdateTime = info.latestUpdateTime;
            existing.remoteScript = remoteScript;
            existing.localScript = localScript;
            existing.url = context.url;
            existing.body = context.body;
            existing.headers = context.headers;
            existing.entity = context.entity;
            existing.baseMeta = existing.baseMeta || (baseEntry && baseEntry.meta ? baseEntry.meta : null);
            existing.localMeta = localMeta;
            existing.remoteMeta = remoteMeta;
            existing.interfacePath = info.interfacePath
                || (info.method ? info.method + ' ' + info.name : (info.name || existing.interfacePath));
            if (info.name) {
                existing.name = info.name;
            }
            if (info.method) {
                existing.method = info.method;
            }
            if (!existing.mergeDirty) {
                existing.mergeText = localScript;
            }
            existing.resolving = false;
            if (conflictPanelApi) {
                conflictPanelApi.refresh(existing);
            }
            return;
        }
        var entry = {
            id: id,
            interfacePath: info.interfacePath || (info.method ? info.method + ' ' + info.name : (info.name || id)),
            name: info.name || '',
            method: info.method || '',
            baseVersion: info.baseVersion,
            latestVersion: info.latestVersion,
            latestUpdateBy: info.latestUpdateBy,
            latestUpdateTime: info.latestUpdateTime,
            baseScript: baseEntry ? baseEntry.script : '',
            localScript: localScript,
            remoteScript: remoteScript,
            url: context.url,
            body: context.body,
            headers: context.headers,
            entity: context.entity,
            baseMeta: baseEntry && baseEntry.meta ? baseEntry.meta : null,
            localMeta: localMeta,
            remoteMeta: remoteMeta,
            mergeText: localScript,
            mergeDirty: false,
            resolving: false,
            mainEl: null,
            setBusy: null
        };
        conflictQueue.push(entry);
        conflictEntryMap[id] = entry;
        if (!conflictPanelApi) {
            showConflictPanel();
        } else {
            conflictPanelApi.add(entry);
        }
    }

    // 将后端返回的合并冲突数据（GitMergeConflictException.MergeConflict）转换为冲突面板条目
    function buildGitMergeEntries(conflict) {
        var files = (conflict && conflict.files) || [];
        var entries = [];
        for (var i = 0; i < files.length; i++) {
            var f = files[i];
            if (!f || !f.path) {
                continue;
            }
            entries.push({
                id: 'git-merge:' + f.path,
                gitMerge: true,
                filePath: f.path,
                reloadId: f.entityId || '',
                interfacePath: f.apiPath || (f.method ? f.method + ' ' + (f.name || f.path) : (f.name || f.path)),
                name: f.name || '',
                method: f.method || '',
                baseDeleted: !!f.baseDeleted,
                localDeleted: !!f.localDeleted,
                remoteDeleted: !!f.remoteDeleted,
                autoMerged: !!f.autoMerged,
                baseScript: f.baseDeleted ? '' : (f.baseContent != null ? String(f.baseContent) : ''),
                localScript: f.localDeleted ? '' : (f.localContent != null ? String(f.localContent) : ''),
                remoteScript: f.remoteDeleted ? '' : (f.remoteContent != null ? String(f.remoteContent) : ''),
                mergeText: null,
                mergeDirty: false,
                resolving: false,
                mainEl: null,
                setBusy: null
            });
        }
        return entries;
    }

    // 处理 Git 合并冲突响应（拉取/提交接口返回 409 CONFLICT）：打开或刷新冲突处理面板
    function handleMergeConflict(conflict, fallbackMessage) {
        if (!conflict || !conflict.files || conflict.files.length === 0) {
            showToast(fallbackMessage || '检测到 Git 合并冲突，但未能解析冲突文件，请检查本地仓库状态', true);
            return;
        }
        gitMergeContext = {
            remoteBranch: conflict.remoteBranch || '',
            localCommit: conflict.localCommit || '',
            remoteCommit: conflict.remoteCommit || '',
            afterLocalCommit: !!conflict.afterLocalCommit,
            message: conflict.commitMessage || '解决冲突并合并远端更新'
        };
        gitMergeResolutions = [];
        var entries = buildGitMergeEntries(conflict);
        for (var i = 0; i < entries.length; i++) {
            var entry = entries[i];
            var existing = conflictEntryMap[entry.id];
            if (existing) {
                // 面板打开期间冲突更新：原位刷新条目
                existing.baseScript = entry.baseScript;
                existing.baseDeleted = entry.baseDeleted;
                existing.localDeleted = entry.localDeleted;
                existing.remoteDeleted = entry.remoteDeleted;
                existing.autoMerged = entry.autoMerged;
                existing.remoteScript = entry.remoteScript;
                if (!existing.mergeDirty) {
                    existing.localScript = entry.localScript;
                    existing.mergeText = null;
                }
                existing.resolving = false;
                if (conflictPanelApi) {
                    conflictPanelApi.refresh(existing);
                }
                continue;
            }
            conflictQueue.push(entry);
            conflictEntryMap[entry.id] = entry;
            if (conflictPanelApi) {
                conflictPanelApi.add(entry);
            }
        }
        if (!conflictPanelApi) {
            showConflictPanel();
        }
        if (conflict.recovered) {
            showToast('检测到上次未完成的合并冲突，已安全恢复并打开冲突处理面板', true);
        } else if (fallbackMessage) {
            showToast(fallbackMessage, true);
        }
    }

    // ===================== 通用提示弹窗 =====================
    function showAlertDialog(titleText, message) {
        ensureOverlayStyle();
        var overlayHost = editorOverlayHost();
        var mask = document.createElement('div');
        mask.className = 'mg-dlg-mask';
        var box = document.createElement('div');
        box.className = 'mg-dlg-box';
        box.style.cssText = 'width:440px;max-width:92vw;';
        var title = document.createElement('div');
        title.className = 'mg-dlg-title';
        title.textContent = titleText;
        var text = document.createElement('div');
        text.className = 'mg-dlg-text';
        text.style.marginTop = '10px';
        text.textContent = message;
        box.appendChild(title);
        box.appendChild(text);
        var footer = document.createElement('div');
        footer.className = 'mg-dlg-footer';
        var ok = makeDialogBtn('知道了', true);
        ok.onclick = function () {
            if (mask.parentElement) {
                mask.parentElement.removeChild(mask);
            }
            if (box.parentElement) {
                box.parentElement.removeChild(box);
            }
        };
        footer.appendChild(ok);
        box.appendChild(footer);
        overlayHost.appendChild(mask);
        overlayHost.appendChild(box);
    }

    // ===================== 拉取校验失败弹窗与强制加载 =====================
    function showValidationDialog(message, issues, forceLoadEnabled) {
        ensureOverlayStyle();
        var overlayHost = editorOverlayHost();
        var mask = document.createElement('div');
        mask.className = 'mg-dlg-mask';
        var box = document.createElement('div');
        box.className = 'mg-dlg-box';
        box.style.cssText = 'width:640px;max-width:92vw;max-height:80vh;';
        var title = document.createElement('div');
        title.className = 'mg-dlg-title';
        title.textContent = '拉取校验未通过';
        var text = document.createElement('div');
        text.className = 'mg-dlg-text';
        text.style.margin = '8px 0 10px 0';
        text.textContent = message;
        box.appendChild(title);
        box.appendChild(text);
        var list = document.createElement('div');
        list.className = 'mg-dlg-list';
        var shown = 0;
        for (var i = 0; i < issues.length; i++) {
            var issue = issues[i] || {};
            if (issue.level !== 'error') {
                continue;
            }
            shown++;
            var row = document.createElement('div');
            row.className = 'mg-dlg-error';
            row.textContent = shown + '. [' + (issue.interfacePath || issue.file || '未知接口') + '] ' + (issue.message || '');
            list.appendChild(row);
        }
        if (shown === 0) {
            list.textContent = '未返回具体问题条目';
        }
        box.appendChild(list);
        var footer = document.createElement('div');
        footer.className = 'mg-dlg-footer';
        var closeBtn = makeDialogBtn('关闭', false);
        function close() {
            if (mask.parentElement) {
                mask.parentElement.removeChild(mask);
            }
            if (box.parentElement) {
                box.parentElement.removeChild(box);
            }
        }
        closeBtn.onclick = close;
        footer.appendChild(closeBtn);
        if (forceLoadEnabled) {
            var forceBtn = makeDialogBtn('强制加载（跳过校验）', false, true);
            forceBtn.onclick = function () {
                close();
                showConfirmDialog('跳过校验强制加载？问题脚本会直接生效且不会自动回滚。', function () {
                    doForceSync();
                });
            };
            footer.appendChild(forceBtn);
        }
        box.appendChild(footer);
        overlayHost.appendChild(mask);
        overlayHost.appendChild(box);
    }

    function doForceSync() {
        fetch('../git-sync?force=true', {
            method: 'POST',
            headers: { 'Magic-Token': getMagicToken() }
        }).then(function (resp) {
            return resp.json();
        }).then(function (data) {
            if (data && data.code === 200) {
                showToast('已强制加载，请刷新页面查看更新', false);
            } else {
                showToast((data && data.message) ? data.message : '强制加载失败', true);
            }
        }).catch(function (err) {
            showToast('强制加载请求失败：' + err.message, true);
        });
    }

    // ===================== 刷新凭证缓存 =====================
    function refreshCredentialCache() {
        fetch('../git-sync/credential/refresh', {
            method: 'POST',
            headers: { 'Magic-Token': getMagicToken() }
        }).then(function (resp) {
            return resp.json();
        }).then(function (data) {
            showToast((data && data.message) ? data.message : '凭证缓存已刷新', !data || data.code !== 200);
        }).catch(function (err) {
            showToast('刷新凭证缓存请求失败：' + err.message, true);
        });
    }

    // ===================== 导出 Markdown 接口文档 =====================
    var docPanelOpen = false;

    function openDocExportPanel() {
        if (docPanelOpen || historyPanelOpen) {
            return;
        }
        docPanelOpen = true;
        hideTip();
        showBusy('正在加载接口树...');
        fetch('../git-sync/doc/tree', {
            method: 'GET',
            headers: { 'Magic-Token': getMagicToken() }
        }).then(function (resp) {
            return resp.json();
        }).then(function (data) {
            hideBusy();
            docPanelOpen = false;
            if (!data || data.code !== 200) {
                showToast((data && data.message) ? data.message : '读取接口树失败', true);
                return;
            }
            showDocPanel(data.data || {});
        }).catch(function (err) {
            hideBusy();
            docPanelOpen = false;
            showToast('读取接口树失败：' + err.message, true);
        });
    }

    // 编辑器皮肤通过 CSS 变量定义在 .magic-editor 根节点上（切换皮肤时动态更新），
    // 导出面板挂到该节点内部才能继承 var(--main-background-color) 等变量并随皮肤实时变化
    function editorOverlayHost() {
        return document.querySelector('.magic-editor') || document.body;
    }

    // 插件弹层样式（导出面板 + 各类对话框）：所有颜色均取编辑器皮肤变量（未定义时回退浅色），
    // 弹层挂在 .magic-editor 内部以继承皮肤变量，切换皮肤时实时生效
    function ensureOverlayStyle() {
        if (document.getElementById('magic-git-overlay-style')) {
            return;
        }
        var style = document.createElement('style');
        style.id = 'magic-git-overlay-style';
        style.innerHTML = '.mg-doc-mask,.mg-dlg-mask{position:fixed;left:0;top:0;right:0;bottom:0;background:rgba(0,0,0,.4);z-index:2147483646}'
            + '.mg-busy-mask{position:fixed;left:0;top:0;right:0;bottom:0;background:rgba(0,0,0,.18);z-index:2147483645;display:flex;align-items:center;justify-content:center}'
            + '.mg-busy-box{padding:10px 18px;border-radius:4px;font-size:13px;box-shadow:0 4px 16px rgba(0,0,0,.25);'
            + 'background:var(--main-background-color,#fff);color:var(--main-color,#303133);border:1px solid var(--dialog-border-color,var(--main-border-color,#bdbdbd))}'
            + '.mg-doc-box,.mg-dlg-box{position:fixed;left:50%;top:50%;transform:translate(-50%,-50%);z-index:2147483646;margin:0;padding:14px 16px;display:flex;flex-direction:column;box-sizing:border-box;font-size:13px;border-radius:4px;'
            + 'background:var(--main-background-color,#fff);color:var(--main-color,#303133);'
            + 'border:1px solid var(--dialog-border-color,var(--main-border-color,#bdbdbd));box-shadow:0 6px 24px rgba(0,0,0,.3)}'
            + '.mg-dlg-title{font-size:14px;font-weight:600;color:var(--header-title-color,var(--main-color,#303133));flex-shrink:0}'
            + '.mg-dlg-sub{font-size:12px;color:var(--header-default-color,#909399);margin-top:4px;flex-shrink:0}'
            + '.mg-dlg-hint{font-size:12px;color:var(--header-default-color,#909399)}'
            + '.mg-dlg-text{font-size:13px;color:var(--main-color,#303133);line-height:1.6;white-space:pre-wrap;word-break:break-all}'
            + '.mg-dlg-link{font-size:12px;color:var(--tab-selected-border-color,var(--input-focus-color,#0784de));cursor:pointer;margin-right:auto}'
            + '.mg-dlg-link:hover{text-decoration:underline}'
            + '.mg-dlg-input{width:100%;box-sizing:border-box;padding:6px 8px;font-size:13px;font-family:inherit;outline:none;'
            + 'border:1px solid var(--input-border-color,#bdbdbd);border-radius:var(--input-border-radius,3px);'
            + 'background:var(--input-background-color,#fff);color:var(--main-color,#303133)}'
            + '.mg-dlg-input:focus{border-color:var(--input-focus-color,#0784de)}'
            + '.mg-dlg-input::placeholder{color:var(--header-default-color,#909399);opacity:.85}'
            + 'textarea.mg-dlg-input{resize:vertical}'
            + '.mg-dlg-footer{display:flex;align-items:center;justify-content:flex-end;flex-wrap:wrap;gap:8px;margin-top:14px;flex-shrink:0}'
            + '.mg-dlg-list{flex:1;min-height:60px;overflow:auto;border:1px solid var(--table-border-color,var(--main-border-color,#bdbdbd));border-radius:3px;padding:8px 10px;background:transparent}'
            + '.mg-dlg-error{font-size:12px;line-height:1.7;color:#f56c6c;word-break:break-all}'
            + '.mg-dlg-col{flex:1;min-width:0;display:flex;flex-direction:column;border:1px solid var(--main-border-color,#bdbdbd);overflow:hidden;background:var(--navbar-body-background-color,var(--main-background-color,#fff))}'
            + '.mg-dlg-col-head{padding:6px 10px;background:var(--main-background-color,#f2f2f2);border-bottom:1px solid var(--main-border-color,#bdbdbd);flex-shrink:0}'
            + '.mg-dlg-col-body{flex:1;overflow:auto;font-family:JetBrainsMono,Consolas,Menlo,monospace;font-size:12px;line-height:20px;white-space:normal;padding:6px 0;color:var(--main-color,#303133)}'
            + '.mg-dlg-diff-line{display:flex;align-items:flex-start;width:max-content;min-width:100%;box-sizing:border-box;min-height:20px;line-height:20px;padding:0 4px 0 0}'
            + '.mg-dlg-ln{flex-shrink:0;width:36px;padding-right:8px;text-align:right;color:var(--header-default-color,#909399);user-select:none;opacity:.85}'
            + '.mg-dlg-code{flex:1;white-space:pre;padding:0 8px}'
            + '.mg-dlg-apply{flex-shrink:0;align-self:center;position:sticky;right:0;z-index:1;height:18px;min-height:18px;line-height:16px;padding:0 6px;margin:1px 4px 1px 0;font-size:11px;font-family:inherit;cursor:pointer;box-sizing:border-box;'
            + 'border:1px solid var(--button-border-color,#adadad);border-radius:2px;background:var(--button-background-color,#e3e3e3);color:var(--button-hover-color,var(--main-color,#303133))}'
            + '.mg-dlg-apply:hover{border-color:var(--button-hover-border-color,#99a0a5);background:var(--button-hover-background-color,#e3f1fa)}'
            + '.mg-dlg-apply-active{background:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));border-color:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));color:#fff}'
            + '.mg-dlg-apply-active:hover{background:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));border-color:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));color:#fff;opacity:.9}'
            + '.mg-dlg-apply-auto{position:static;cursor:default;background:transparent;border-color:transparent;color:var(--header-default-color,#909399)}'
            + '.mg-dlg-apply-auto:hover{background:transparent;border-color:transparent}'
            + '.mg-dlg-diff-add{background:rgba(46,160,67,.18)}'
            + '.mg-dlg-diff-del{background:rgba(248,81,73,.18)}'
            + '.mg-dlg-merge{flex:1.1;min-height:0;display:flex;flex-direction:column;margin-top:10px}'
            + '.mg-dlg-merge-bar{display:flex;align-items:center;flex-wrap:wrap;gap:8px;margin-bottom:6px;flex-shrink:0}'
            + '.mg-dlg-editor-wrap{flex:1;min-height:80px;display:flex;overflow:hidden;box-sizing:border-box;border:1px solid var(--input-border-color,#bdbdbd);border-radius:0;background:var(--input-background-color,#fff)}'
            + '.mg-dlg-editor-wrap:focus-within{border-color:var(--input-focus-color,#0784de)}'
            + '.mg-dlg-editor-gutter{flex-shrink:0;width:40px;box-sizing:border-box;overflow:hidden;padding:6px 8px 6px 0;text-align:right;white-space:pre;user-select:none;'
            + 'font-family:JetBrainsMono,Consolas,Menlo,monospace;font-size:12px;line-height:20px;color:var(--header-default-color,#909399);'
            + 'background:var(--navbar-body-background-color,transparent);border-right:1px solid var(--main-border-color,#bdbdbd)}'
            + '.mg-dlg-editor{flex:1;min-width:0;min-height:80px;width:auto;box-sizing:border-box;resize:none;font-family:JetBrainsMono,Consolas,Menlo,monospace;font-size:12px;line-height:20px;white-space:pre;overflow:auto;padding:6px 10px;'
            + 'border:none;border-radius:0;background:transparent;color:var(--main-color,#303133);outline:none}'
            + '.mg-doc-btn,.mg-dlg-btn{height:var(--button-height,24px);min-height:24px;line-height:normal;padding:0 12px;margin:0;font-size:12px;font-family:inherit;cursor:pointer;box-sizing:border-box;'
            + 'border:1px solid var(--button-border-color,#adadad);border-radius:var(--input-border-radius,2px);'
            + 'background:var(--button-background-color,#e3e3e3);color:var(--button-hover-color,var(--main-color,#303133))}'
            + '.mg-doc-btn:hover,.mg-dlg-btn:hover{border-color:var(--button-hover-border-color,#99a0a5);background:var(--button-hover-background-color,#e3f1fa);'
            + 'color:var(--button-hover-color,var(--main-color,#303133))}'
            + '.mg-doc-btn:disabled,.mg-dlg-btn:disabled{color:var(--button-disabled-color,#bdbdbd);cursor:not-allowed}'
            + '.mg-doc-btn-primary,.mg-dlg-btn-primary{border-color:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));'
            + 'background:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));color:#fff}'
            + '.mg-doc-btn-primary:hover,.mg-dlg-btn-primary:hover{border-color:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));'
            + 'background:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));color:#fff;opacity:.88}'
            + '.mg-doc-btn-danger,.mg-dlg-btn-danger{border-color:#d9534f;background:#d9534f;color:#fff}'
            + '.mg-doc-btn-danger:hover,.mg-dlg-btn-danger:hover{border-color:#c9302c;background:#c9302c;color:#fff;opacity:.95}'
            + '.mg-doc-box{width:680px;max-width:94vw;height:80vh;padding:18px 20px;border-radius:6px;box-shadow:0 4px 16px rgba(0,0,0,.25)}'
            + '.mg-doc-title{font-size:14px;font-weight:600;color:var(--header-title-color,var(--main-color,#303133));margin:0 0 10px 0;flex-shrink:0}'
            + '.mg-doc-input{width:100%;height:28px;line-height:28px;box-sizing:border-box;padding:0 8px;margin:0 0 8px 0;font-size:13px;font-family:inherit;outline:none;flex-shrink:0;'
            + 'border:1px solid var(--input-border-color,#bdbdbd);border-radius:var(--input-border-radius,2px);'
            + 'background:var(--input-background-color,#fff);color:var(--main-color,#303133)}'
            + '.mg-doc-input:focus{border-color:var(--input-focus-color,#0784de)}'
            + '.mg-doc-input::placeholder{color:var(--header-default-color,#909399);opacity:.85}'
            + '.mg-doc-hint{font-size:12px;color:var(--header-default-color,#909399);margin:0 0 8px 0;flex-shrink:0}'
            + '.mg-doc-autopick{display:flex;align-items:center;flex-wrap:wrap;gap:6px;font-size:12px;color:var(--header-default-color,#909399);margin:0 0 8px 0;flex-shrink:0}'
            + '.mg-doc-autopick-input{width:52px;height:24px;line-height:24px;box-sizing:border-box;padding:0 4px;font-size:12px;font-family:inherit;outline:none;text-align:center;'
            + 'border:1px solid var(--input-border-color,#bdbdbd);border-radius:var(--input-border-radius,2px);'
            + 'background:var(--input-background-color,#fff);color:var(--main-color,#303133)}'
            + '.mg-doc-autopick-input:focus{border-color:var(--input-focus-color,#0784de)}'
            + '.mg-doc-autopick-tip{color:var(--header-default-color,#909399);opacity:.9}'
            + '.mg-doc-list{flex:1;min-height:0;overflow:auto;padding:4px 0;border-radius:2px;'
            + 'border:1px solid var(--table-border-color,var(--main-border-color,#bdbdbd));background:transparent}'
            + '.mg-doc-tree,.mg-doc-children{list-style:none;margin:0;padding:0}'
            + '.mg-doc-item{display:block}'
            + '.mg-doc-row{display:flex;align-items:center;height:20px;line-height:20px;margin:0;padding:0 8px 0 5px;font-size:13px;white-space:nowrap;cursor:pointer}'
            + '.mg-doc-row:hover{background:var(--tree-hover-background-color,var(--main-hover-icon-background-color,var(--button-hover-background-color,rgba(128,128,128,.12))))}'
            + '.mg-doc-cb{display:inline-flex;align-items:center;justify-content:center;flex-shrink:0;margin:0 3px 0 0;vertical-align:middle}'
            + '.mg-doc-cb-input{display:none}'
            + '.mg-doc-cb-label{position:relative;display:inline-block;width:12px;height:12px;cursor:pointer;user-select:none;color:var(--checkbox-text-color,#fff);font-size:12px}'
            + '.mg-doc-cb-label:after{content:"";position:absolute;left:0;top:0;width:12px;height:12px;line-height:12px;text-align:center;font-size:12px;color:var(--checkbox-text-color,#fff);'
            + 'background-color:var(--checkbox-background-color,#fff);border:1px solid var(--checkbox-border-color,#b0b0b0)}'
            + '.mg-doc-cb-input:checked+.mg-doc-cb-label:after{content:"\\2714";background-color:var(--checkbox-selected-background-color,#4F9EE3);'
            + 'border-color:var(--checkbox-selected-border-color,var(--checkbox-selected-background-color,#4F9EE3))}'
            + '.mg-doc-cb-label.mg-doc-cb-half:after{content:"\\2501";background-color:var(--checkbox-selected-background-color,#4F9EE3);'
            + 'border-color:var(--checkbox-selected-border-color,var(--checkbox-selected-background-color,#4F9EE3))}'
            + '.mg-doc-arrow{display:inline-flex;align-items:center;justify-content:center;flex-shrink:0;width:16px;height:16px;margin:0 2px 0 0;color:var(--tree-icon-color,var(--header-default-color,#909399))}'
            + '.mg-doc-arrow svg{display:block;width:14px;height:14px;transition:transform .15s}'
            + '.mg-doc-arrow-collapsed svg{transform:rotate(-90deg)}'
            + '.mg-doc-icon{display:inline-flex;align-items:center;justify-content:center;flex-shrink:0;margin:0 2px 0 0;color:var(--tree-icon-color,var(--header-default-color,#909399))}'
            + '.mg-doc-icon svg{display:block;width:15px;height:15px;fill:currentColor}'
            + '.mg-doc-method{display:inline-flex;align-items:center;flex-shrink:0;margin:0 4px 0 0}'
            + '.mg-doc-method svg{display:block;height:12px}'
            + '.mg-doc-label{color:var(--resource-label-color,var(--main-color,#303133));cursor:pointer;white-space:nowrap}'
            + '.mg-doc-path{color:var(--resource-span-color,var(--header-default-color,#909399));font-size:12px;margin-left:1px}'
            + '.mg-doc-empty{font-size:13px;color:var(--header-default-color,#909399);padding:8px 10px}'
            + '.mg-doc-footer{display:flex;justify-content:flex-end;gap:10px;margin:12px 0 0 0;flex-shrink:0}'
            + '.mg-conflict-panel{padding:14px 16px;overflow:hidden}'
            + '.mg-conflict-layout{display:flex;flex:1;min-height:0;gap:12px;margin-top:10px}'
            + '.mg-conflict-side{width:230px;flex-shrink:0;display:flex;flex-direction:column;min-height:0;border:1px solid var(--main-border-color,#bdbdbd);border-radius:3px;'
            + 'background:var(--navbar-body-background-color,var(--main-background-color,#fff))}'
            + '.mg-conflict-side-title{padding:8px 10px;font-size:12px;font-weight:600;color:var(--header-title-color,var(--main-color,#303133));border-bottom:1px solid var(--main-border-color,#bdbdbd);flex-shrink:0}'
            + '.mg-conflict-list{flex:1;min-height:0;overflow:auto;padding:4px}'
            + '.mg-conflict-item{padding:6px 8px;border-radius:3px;cursor:pointer;margin-bottom:2px;border-left:3px solid transparent}'
            + '.mg-conflict-item:hover{background:var(--main-hover-icon-background-color,var(--button-hover-background-color,rgba(128,128,128,.12)))}'
            + '.mg-conflict-item.mg-conflict-active{background:var(--button-hover-background-color,#e3f1fa);border-left-color:var(--tab-selected-border-color,var(--input-focus-color,#3574F0))}'
            + '.mg-conflict-item-title{font-size:12px;line-height:1.5;color:var(--main-color,#303133);word-break:break-all;display:flex;align-items:flex-start;gap:4px}'
            + '.mg-conflict-item-title:before{content:"";width:6px;height:6px;border-radius:50%;background:#f56c6c;flex-shrink:0;margin-top:5px}'
            + '.mg-conflict-item-sub{font-size:11px;color:var(--header-default-color,#909399);margin-top:2px;padding-left:10px;word-break:break-all}'
            + '.mg-conflict-batch{display:flex;flex-direction:column;gap:6px;padding:8px;border-top:1px solid var(--main-border-color,#bdbdbd);flex-shrink:0}'
            + '.mg-conflict-batch .mg-dlg-btn{width:100%}'
            + '.mg-conflict-main{flex:1;min-width:0;min-height:0;display:flex;flex-direction:column}'
            + '.mg-compose-box{padding:14px 16px;overflow:hidden}'
            + '.mg-compose-list{flex:1;min-height:120px;max-height:52vh;overflow:auto;margin-top:10px;border:1px solid var(--main-border-color,#bdbdbd);border-radius:3px;padding:6px 8px;font-family:JetBrainsMono,Consolas,Menlo,monospace;font-size:12px;line-height:20px;background:var(--input-background-color,#fff)}'
            + '.mg-compose-group-title{font-size:11px;color:var(--header-default-color,#909399);margin:6px 0 2px 0;user-select:none;font-family:inherit;font-weight:600}'
            + '.mg-compose-empty{font-size:11px;color:var(--header-default-color,#909399);padding:0 0 0 4px;font-family:inherit}'
            + '.mg-compose-row{display:flex;align-items:flex-start;gap:6px;padding:1px 2px;cursor:pointer;user-select:none}'
            + '.mg-compose-row:hover{background:var(--main-hover-icon-background-color,var(--button-hover-background-color,rgba(128,128,128,.12)))}'
            + '.mg-compose-cb{flex-shrink:0;margin:4px 0 0 0;cursor:pointer}'
            + '.mg-compose-tag{flex-shrink:0;font-size:11px;line-height:16px;margin-top:2px;padding:0 4px;border-radius:2px;font-family:inherit}'
            + '.mg-compose-local .mg-compose-tag{background:rgba(46,160,67,.18);color:#2e7d32}'
            + '.mg-compose-remote .mg-compose-tag{background:rgba(53,116,240,.16);color:#3574F0}'
            + '.mg-compose-code{flex:1;min-width:0;white-space:pre-wrap;word-break:break-all;color:var(--main-color,#303133)}'
            // 代码历史与回退面板
            + '.mg-hist-box{width:980px;max-width:96vw;height:86vh;max-height:86vh;padding:14px 16px;overflow:hidden}'
            + '.mg-hist-head{display:flex;align-items:center;justify-content:space-between;flex-shrink:0}'
            + '.mg-hist-title{font-size:14px;font-weight:600;color:var(--header-title-color,var(--main-color,#303133))}'
            + '.mg-hist-close{border:none;background:transparent;color:var(--header-default-color,#909399);font-size:20px;line-height:20px;cursor:pointer;padding:0 4px}'
            + '.mg-hist-close:hover{color:var(--main-color,#303133)}'
            + '.mg-hist-toolbar{display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin-top:10px;flex-shrink:0}'
            + '.mg-hist-tab{height:24px;padding:0 12px;font-size:12px;font-family:inherit;cursor:pointer;box-sizing:border-box;border-radius:var(--input-border-radius,2px);'
            + 'border:1px solid var(--button-border-color,#adadad);background:var(--button-background-color,#e3e3e3);color:var(--button-hover-color,var(--main-color,#303133))}'
            + '.mg-hist-tab:hover{border-color:var(--button-hover-border-color,#99a0a5);background:var(--button-hover-background-color,#e3f1fa)}'
            + '.mg-hist-tab:disabled{opacity:.5;cursor:not-allowed}'
            + '.mg-hist-tab-active,.mg-hist-tab-active:hover{border-color:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));'
            + 'background:var(--tab-selected-border-color,var(--input-focus-color,#3574F0));color:#fff}'
            + '.mg-hist-search{flex:1;min-width:180px;height:26px;line-height:26px;margin:0;padding:0 8px}'
            + '.mg-hist-notice{font-size:12px;color:#e6a23c;margin-top:6px;flex-shrink:0}'
            + '.mg-hist-body{display:flex;flex:1;min-height:0;gap:12px;margin-top:8px}'
            + '.mg-hist-left{width:320px;flex-shrink:0;display:flex;flex-direction:column;min-height:0;border:1px solid var(--main-border-color,#bdbdbd);border-radius:3px;'
            + 'background:var(--navbar-body-background-color,var(--main-background-color,#fff))}'
            + '.mg-hist-list{flex:1;min-height:0;overflow:auto;padding:4px}'
            + '.mg-hist-item{padding:6px 8px;border-radius:3px;cursor:pointer;margin-bottom:2px;border-left:3px solid transparent}'
            + '.mg-hist-item:hover{background:var(--main-hover-icon-background-color,var(--button-hover-background-color,rgba(128,128,128,.12)))}'
            + '.mg-hist-item.mg-hist-active{background:var(--button-hover-background-color,#e3f1fa);border-left-color:var(--tab-selected-border-color,var(--input-focus-color,#3574F0))}'
            + '.mg-hist-item-subject{font-size:12px;line-height:1.5;color:var(--main-color,#303133);word-break:break-all}'
            + '.mg-hist-item-meta{font-size:11px;color:var(--header-default-color,#909399);margin-top:2px;display:flex;flex-wrap:wrap;gap:6px;word-break:break-all}'
            + '.mg-hist-item-id{font-family:JetBrainsMono,Consolas,Menlo,monospace}'
            + '.mg-hist-tag-del{display:inline-block;margin-top:2px;font-size:11px;padding:0 4px;border-radius:2px;background:rgba(248,81,73,.18);color:#d9534f}'
            + '.mg-hist-more{width:100%;margin:6px 0 2px}'
            + '.mg-hist-right{flex:1;min-width:0;min-height:0;display:flex;flex-direction:column}'
            + '.mg-hist-detail-head{flex-shrink:0;padding-bottom:8px;border-bottom:1px solid var(--main-border-color,#bdbdbd)}'
            + '.mg-hist-detail-subject{font-size:13px;font-weight:600;color:var(--main-color,#303133);word-break:break-all}'
            + '.mg-hist-detail-msg{font-size:12px;color:var(--header-default-color,#909399);margin-top:4px;white-space:pre-wrap;word-break:break-all;max-height:60px;overflow:auto}'
            + '.mg-hist-files-box{flex-shrink:0;margin-top:8px;border:1px solid var(--table-border-color,var(--main-border-color,#bdbdbd));border-radius:3px;overflow:hidden;'
            + 'background:var(--navbar-body-background-color,var(--main-background-color,#fff))}'
            + '.mg-hist-files-head{padding:4px 8px;font-size:11px;line-height:16px;color:var(--header-default-color,#909399);'
            + 'background:rgba(128,128,128,.08);border-bottom:1px solid var(--table-border-color,var(--main-border-color,#bdbdbd))}'
            + '.mg-hist-files{max-height:132px;overflow:auto}'
            + '.mg-hist-file{display:flex;align-items:center;gap:6px;padding:4px 8px;cursor:pointer;border-left:3px solid transparent;'
            + 'border-bottom:1px solid rgba(128,128,128,.1)}'
            + '.mg-hist-file:last-child{border-bottom:none}'
            + '.mg-hist-file:hover{background:var(--main-hover-icon-background-color,var(--button-hover-background-color,rgba(128,128,128,.12)))}'
            + '.mg-hist-file-active,.mg-hist-file-active:hover{background:var(--button-hover-background-color,#e3f1fa);'
            + 'border-left-color:var(--tab-selected-border-color,var(--input-focus-color,#3574F0))}'
            + '.mg-hist-file-badge{flex-shrink:0;width:16px;height:16px;line-height:16px;text-align:center;font-size:10px;font-weight:600;border-radius:2px;'
            + 'font-family:JetBrainsMono,Consolas,Menlo,monospace}'
            + '.mg-hist-badge-add{background:rgba(46,160,67,.18);color:#2e7d32}'
            + '.mg-hist-badge-mod{background:rgba(53,116,240,.16);color:#3574F0}'
            + '.mg-hist-badge-del{background:rgba(248,81,73,.18);color:#d9534f}'
            + '.mg-hist-badge-ren{background:rgba(230,162,60,.2);color:#b88230}'
            + '.mg-hist-file-main{flex:1;min-width:0;display:flex;flex-direction:column}'
            + '.mg-hist-file-path{font-size:12px;line-height:18px;font-family:JetBrainsMono,Consolas,Menlo,monospace;color:var(--main-color,#303133);'
            + 'overflow:hidden;text-overflow:ellipsis;white-space:nowrap}'
            + '.mg-hist-file-old{font-size:11px;line-height:14px;font-family:JetBrainsMono,Consolas,Menlo,monospace;color:var(--header-default-color,#909399);'
            + 'overflow:hidden;text-overflow:ellipsis;white-space:nowrap}'
            + '.mg-hist-file-lock{flex-shrink:0;font-size:10px;line-height:14px;padding:0 4px;border-radius:2px;color:var(--header-default-color,#909399);'
            + 'border:1px solid var(--table-border-color,var(--main-border-color,#d0d0d0))}'
            + '.mg-hist-diff-title{font-size:12px;color:var(--main-color,#303133);margin-top:8px;flex-shrink:0;display:flex;align-items:center;gap:8px;flex-wrap:wrap}'
            + '.mg-hist-file-name{font-family:JetBrainsMono,Consolas,Menlo,monospace;font-weight:600;word-break:break-all}'
            + '.mg-hist-diff-stats{font-size:11px;color:var(--header-default-color,#909399)}'
            + '.mg-hist-diff{flex:1;min-height:0;overflow:auto;margin-top:6px;border:1px solid var(--table-border-color,var(--main-border-color,#bdbdbd));'
            + 'border-radius:2px;background:var(--input-background-color,transparent);padding:4px 0;font-family:JetBrainsMono,Consolas,Menlo,monospace;font-size:12px;line-height:20px}'
            + '.mg-hist-diff-note{font-size:11px;color:var(--header-default-color,#909399);padding:2px 10px 4px 10px;font-family:inherit}'
            + '.mg-hist-detail-footer{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-top:10px;flex-shrink:0;flex-wrap:wrap}'
            + '.mg-hist-hint{font-size:12px;color:var(--header-default-color,#909399);flex:1;min-width:160px;line-height:1.5}'
            + '.mg-hist-rollback{flex-shrink:0}'
            + '.mg-hist-full-rollback{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-top:8px;flex-shrink:0;flex-wrap:wrap}'
            // 提交弹窗（选择性提交）：左侧本地变更文件列表 + 右侧修改内容预览
            + '.mg-commit-box{width:920px;max-width:96vw;height:82vh;max-height:82vh;padding:14px 16px;overflow:hidden}'
            + '.mg-commit-head{display:flex;align-items:center;justify-content:space-between;gap:8px;margin-top:10px;flex-shrink:0;font-size:12px;color:var(--header-default-color,#909399)}'
            + '.mg-commit-all{display:flex;align-items:center;flex-shrink:0;font-size:13px;color:var(--main-color,#303133);cursor:pointer;user-select:none}'
            + '.mg-commit-count{flex-shrink:0}'
            + '.mg-commit-body{display:flex;flex:1;min-height:0;gap:12px;margin-top:6px}'
            + '.mg-commit-left{width:300px;flex-shrink:0;display:flex;flex-direction:column;min-height:0}'
            + '.mg-commit-list{flex:1;min-height:80px;overflow:auto;padding:4px 8px;border:1px solid var(--table-border-color,var(--main-border-color,#bdbdbd));border-radius:2px;background:transparent}'
            + '.mg-commit-row{display:flex;align-items:flex-start;margin:0;padding:5px 4px;border-bottom:1px solid rgba(128,128,128,.12);border-left:3px solid transparent;cursor:pointer}'
            + '.mg-commit-row:last-child{border-bottom:none}'
            + '.mg-commit-row:hover{background:var(--main-hover-icon-background-color,var(--button-hover-background-color,rgba(128,128,128,.12)))}'
            + '.mg-commit-row.mg-commit-row-active{background:var(--button-hover-background-color,#e3f1fa);border-left-color:var(--tab-selected-border-color,var(--input-focus-color,#3574F0))}'
            + '.mg-commit-row .mg-doc-cb{margin-top:2px}'
            + '.mg-commit-info{flex:1;min-width:0;cursor:pointer}'
            + '.mg-commit-line{display:flex;align-items:center;flex-wrap:wrap;gap:4px;font-size:13px;line-height:1.5}'
            + '.mg-commit-tag{display:inline-block;flex-shrink:0;font-size:11px;line-height:16px;padding:0 4px;border-radius:2px;vertical-align:middle}'
            + '.mg-commit-tag-add{background:rgba(46,160,67,.18);color:#2e7d32}'
            + '.mg-commit-tag-modify{background:rgba(53,116,240,.16);color:#3574F0}'
            + '.mg-commit-tag-delete{background:rgba(248,81,73,.18);color:#d9534f}'
            + '.mg-commit-tag-conflict{background:rgba(230,162,60,.2);color:#e6a23c}'
            + '.mg-commit-kind{display:inline-block;flex-shrink:0;font-size:11px;line-height:16px;padding:0 4px;border-radius:2px;border:1px solid transparent;vertical-align:middle}'
            + '.mg-commit-kind-api{color:#2f7fd8;border-color:rgba(53,116,240,.45);background:rgba(53,116,240,.06)}'
            + '.mg-commit-kind-function{color:#7c5cd6;border-color:rgba(124,92,214,.45);background:rgba(124,92,214,.06)}'
            + '.mg-commit-kind-task{color:#c77d1a;border-color:rgba(199,125,26,.45);background:rgba(199,125,26,.06)}'
            + '.mg-commit-kind-group{color:#3c8f7a;border-color:rgba(60,143,122,.45);background:rgba(60,143,122,.06)}'
            + '.mg-commit-kind-other{color:#8a8f99;border-color:rgba(138,143,153,.45);background:rgba(138,143,153,.06)}'
            + '.mg-commit-name{font-weight:600;color:var(--main-color,#303133);word-break:break-all}'
            + '.mg-commit-api{font-size:12px;color:var(--header-default-color,#909399);word-break:break-all}'
            + '.mg-commit-path{font-size:11px;color:var(--header-default-color,#909399);font-family:JetBrainsMono,Consolas,Menlo,monospace;margin-top:2px;word-break:break-all}'
            + '.mg-commit-textarea{height:64px;margin-top:10px;flex-shrink:0}'
            + '.mg-commit-list-tip{font-size:12px;color:var(--header-default-color,#909399);margin-top:8px;flex-shrink:0}'
            + '.mg-commit-diff-panel{flex:1;min-width:0;min-height:0;display:flex;flex-direction:column}'
            + '.mg-commit-diff-head{display:flex;align-items:center;flex-wrap:wrap;gap:8px;flex-shrink:0;font-size:12px;color:var(--main-color,#303133);padding-bottom:2px}'
            + '.mg-commit-diff-empty{margin-top:8px}';
        (document.head || document.body).appendChild(style);
    }

    // 与编辑器左侧资源树默认排序一致（分组在前、接口在后，同级按 name 做 zh-CN 升序），
    // 递归应用到导出面板整棵接口树
    function sortDocNodesByName(list) {
        return (list || []).slice().sort(function (a, b) {
            var an = a && a.name != null ? String(a.name) : '';
            var bn = b && b.name != null ? String(b.name) : '';
            return an.localeCompare(bn, 'zh-CN');
        });
    }

    function sortDocTreeByName(tree) {
        function sortGroup(group) {
            if (!group) {
                return group;
            }
            group.apis = sortDocNodesByName(group.apis);
            group.children = sortDocNodesByName(group.children).map(sortGroup);
            return group;
        }
        var result = tree || {};
        result.rootApis = sortDocNodesByName(result.rootApis);
        result.groups = sortDocNodesByName(result.groups).map(sortGroup);
        return result;
    }

    function showDocPanel(tree) {
        ensureOverlayStyle();
        tree = sortDocTreeByName(tree || {});
        var selectedIds = {};
        var selectedGroups = {};
        var overlayHost = editorOverlayHost();
        var cbSeq = 0;

        var mask = document.createElement('div');
        mask.className = 'mg-doc-mask';
        var box = document.createElement('div');
        box.className = 'mg-doc-box magic-git-doc-panel';

        var title = document.createElement('div');
        title.className = 'mg-doc-title';
        title.textContent = '导出接口文档（Markdown）';
        box.appendChild(title);

        var searchInput = document.createElement('input');
        searchInput.type = 'text';
        searchInput.className = 'mg-doc-input';
        searchInput.placeholder = '搜索接口 / 函数 / 分组（空格分隔多关键词）';
        box.appendChild(searchInput);

        var hint = document.createElement('div');
        hint.className = 'mg-doc-hint';
        hint.textContent = '勾选分组或接口导出，不选则导出全部。';
        box.appendChild(hint);

        // 按最近 N 天内修改时间自动勾选接口（默认 7 天，可修改天数后回车或点应用重新勾选）
        var autoBar = document.createElement('div');
        autoBar.className = 'mg-doc-autopick';
        var autoPre = document.createElement('span');
        autoPre.textContent = '自动勾选最近';
        var autoDaysInput = document.createElement('input');
        autoDaysInput.type = 'number';
        autoDaysInput.min = '1';
        autoDaysInput.step = '1';
        autoDaysInput.value = '7';
        autoDaysInput.className = 'mg-doc-autopick-input';
        autoDaysInput.title = '输入天数后回车或点应用，按修改时间重新勾选';
        var autoPost = document.createElement('span');
        autoPost.textContent = '天内修改的接口';
        var autoApplyBtn = document.createElement('button');
        autoApplyBtn.type = 'button';
        autoApplyBtn.className = 'mg-doc-btn';
        autoApplyBtn.textContent = '应用';
        autoApplyBtn.title = '按输入的天数重新自动勾选（会覆盖当前勾选）';
        var autoTip = document.createElement('span');
        autoTip.className = 'mg-doc-autopick-tip';
        autoBar.appendChild(autoPre);
        autoBar.appendChild(autoDaysInput);
        autoBar.appendChild(autoPost);
        autoBar.appendChild(autoApplyBtn);
        autoBar.appendChild(autoTip);
        box.appendChild(autoBar);

        var list = document.createElement('div');
        list.className = 'mg-doc-list';

        // 以下图标与编辑器原生导出弹窗（magic-resource-choose / magic-tree）保持一致：
        // 箭头 arrow-bottom、文件夹 list 与 magic-text-icon 方法文字图标
        var ICON_ARROW = '<svg viewBox="0 0 1024 1024" aria-hidden="true"><path d="M512 693.333c-14.933 0-29.867-4.266-40.533-14.933L194.133 443.733c-27.733-23.466-29.866-64-8.533-89.6 23.467-27.733 64-29.866 89.6-8.533L512 546.133 748.8 345.6c27.733-23.467 68.267-19.2 89.6 8.533 23.467 27.734 19.2 68.267-8.533 89.6L552.533 678.4c-10.666 10.667-25.6 14.933-40.533 14.933z"/></svg>';
        var ICON_FOLDER = '<svg viewBox="0 0 1024 1024" aria-hidden="true"><path d="M876.48 247.554H540.475l-28.019-40.447c-28.676-53.324-36.215-80.893-80.893-80.893H148.436c-44.678 0-80.894 36.215-80.894 80.893V813.81c0 44.677 36.216 80.893 80.894 80.893h728.043c44.678 0 80.894-36.216 80.894-80.893V328.448c0-44.678-36.216-80.894-80.894-80.894z"/></svg>';
        var METHOD_STYLES = {
            GET: ['GET', '#0cbb52'],
            POST: ['POST', '#FFB400'],
            DELETE: ['DEL', '#EB2013'],
            PUT: ['PUT', '#097BED']
        };

        // 方法文字图标：与编辑器 magic-text-icon 一致（SVG <text>，宽度=字数*9，高 12）
        function makeMethodIcon(method) {
            var upper = String(method || 'GET').toUpperCase();
            var style = METHOD_STYLES[upper];
            var text = style ? style[0] : upper;
            var color = style ? style[1] : 'var(--main-icon-color,#4c7ac2)';
            var width = text.length * 9;
            var svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
            svg.setAttribute('xmlns', 'http://www.w3.org/2000/svg');
            svg.setAttribute('width', String(width));
            svg.setAttribute('height', '12');
            svg.setAttribute('font-size', '10');
            svg.setAttribute('font-weight', 'bolder');
            svg.setAttribute('font-family', 'inherit');
            var textEl = document.createElementNS('http://www.w3.org/2000/svg', 'text');
            textEl.setAttribute('x', String(width / 2));
            textEl.setAttribute('y', '8');
            textEl.setAttribute('fill', color);
            textEl.setAttribute('style', 'dominant-baseline:middle;text-anchor:middle');
            textEl.textContent = text;
            svg.appendChild(textEl);
            var wrap = document.createElement('span');
            wrap.className = 'mg-doc-method';
            wrap.appendChild(svg);
            return wrap;
        }

        // 复刻编辑器导出弹窗的 magic-checkbox 外观：隐藏原生 input + label 绘制 12px 方框，
        // 支持 未选 / 半选(─) / 选中(✔) 三态
        function createCheckbox(onChange) {
            cbSeq++;
            var cbId = 'mg-doc-cb-' + cbSeq;
            var wrap = document.createElement('span');
            wrap.className = 'mg-doc-cb';
            var cb = document.createElement('input');
            cb.type = 'checkbox';
            cb.id = cbId;
            cb.className = 'mg-doc-cb-input';
            cb.onchange = function () { onChange(cb.checked); };
            var cbLabel = document.createElement('label');
            cbLabel.className = 'mg-doc-cb-label';
            cbLabel.setAttribute('for', cbId);
            wrap.appendChild(cb);
            wrap.appendChild(cbLabel);
            return {
                el: wrap,
                input: cb,
                setState: function (state) {
                    cb.checked = state === 'checked';
                    cbLabel.className = 'mg-doc-cb-label' + (state === 'half' ? ' mg-doc-cb-half' : '');
                }
            };
        }

        function lowerHay(parts) {
            var text = '';
            for (var i = 0; i < parts.length; i++) {
                text += ' ' + (parts[i] == null ? '' : parts[i]);
            }
            return text.toLowerCase();
        }

        function collectApiNodes(node, out) {
            for (var i = 0; i < node.children.length; i++) {
                var child = node.children[i];
                if (child.kind === 'api') {
                    out.push(child);
                } else {
                    collectApiNodes(child, out);
                }
            }
            return out;
        }

        function collectGroupNodes(node, out) {
            for (var i = 0; i < node.children.length; i++) {
                var child = node.children[i];
                if (child.kind === 'group') {
                    out.push(child);
                    collectGroupNodes(child, out);
                }
            }
            return out;
        }

        // 虚拟根节点不渲染勾选框（ctrl 为空），状态同步时判空
        function setNodeState(node, state) {
            if (node.ctrl) {
                node.ctrl.setState(state);
            }
        }

        // 分组/根节点三态：后代接口全选=选中(蓝底✔)，部分=半选(蓝底─)，0=未选；仅全选的分组记入 groupIds
        function refreshNodeState(node) {
            if (node.kind === 'api') {
                setNodeState(node, selectedIds[node.api.id] ? 'checked' : 'unchecked');
                return;
            }
            var apiNodes = collectApiNodes(node, []);
            var selected = 0;
            for (var i = 0; i < apiNodes.length; i++) {
                if (selectedIds[apiNodes[i].api.id]) {
                    selected++;
                }
            }
            if (apiNodes.length > 0 && selected === apiNodes.length) {
                setNodeState(node, 'checked');
                if (node.kind === 'group') {
                    selectedGroups[node.group.id] = true;
                }
            } else {
                setNodeState(node, selected === 0 ? 'unchecked' : 'half');
                if (node.kind === 'group') {
                    delete selectedGroups[node.group.id];
                }
            }
        }

        function syncAncestors(node) {
            var cur = node ? node.parent : null;
            while (cur) {
                refreshNodeState(cur);
                cur = cur.parent;
            }
        }

        // 勾选/取消：分组/根节点递归作用于全部后代接口与子分组，再向上刷新祖先三态
        function toggleNode(node, checked) {
            if (node.kind === 'api') {
                if (checked) {
                    selectedIds[node.api.id] = true;
                } else {
                    delete selectedIds[node.api.id];
                }
                setNodeState(node, checked ? 'checked' : 'unchecked');
                syncAncestors(node);
                return;
            }
            var apiNodes = collectApiNodes(node, []);
            for (var i = 0; i < apiNodes.length; i++) {
                if (checked) {
                    selectedIds[apiNodes[i].api.id] = true;
                } else {
                    delete selectedIds[apiNodes[i].api.id];
                }
                setNodeState(apiNodes[i], checked ? 'checked' : 'unchecked');
            }
            var groupNodes = collectGroupNodes(node, []);
            for (var g = 0; g < groupNodes.length; g++) {
                if (checked) {
                    selectedGroups[groupNodes[g].group.id] = true;
                } else {
                    delete selectedGroups[groupNodes[g].group.id];
                }
                setNodeState(groupNodes[g], checked ? 'checked' : 'unchecked');
            }
            setNodeState(node, checked ? 'checked' : 'unchecked');
            if (node.kind === 'group') {
                if (checked) {
                    selectedGroups[node.group.id] = true;
                } else {
                    delete selectedGroups[node.group.id];
                }
            }
            syncAncestors(node);
        }

        // 复刻原生 magic-tree 节点：勾选框 + 折叠箭头 + 图标 + 标签 + 路径，分组可展开/折叠
        function makeNode(kind, opts) {
            var node = {
                kind: kind,
                depth: opts.depth,
                group: opts.group || null,
                api: opts.api || null,
                parent: opts.parent || null,
                hay: opts.hay || '',
                // 默认折叠（搜索时由 applyOpenState 临时展开命中分支）
                opened: false,
                children: [],
                el: null,
                row: null,
                childrenEl: null,
                arrow: null,
                ctrl: null
            };
            var li = document.createElement('li');
            li.className = 'mg-doc-item';
            var row = document.createElement('div');
            row.className = 'mg-doc-row';
            row.style.paddingLeft = (opts.depth * 17 + 5) + 'px';
            var ctrl = createCheckbox(function (checked) {
                toggleNode(node, checked);
            });
            node.ctrl = ctrl;
            row.appendChild(ctrl.el);
            if (kind === 'api') {
                row.appendChild(makeMethodIcon(opts.api && opts.api.method));
            } else {
                var arrow = document.createElement('span');
                arrow.className = 'mg-doc-arrow';
                arrow.innerHTML = ICON_ARROW;
                arrow.onclick = function (e) {
                    e.stopPropagation();
                    node.opened = !node.opened;
                    applyOpenState(rootNode, searchActive);
                };
                node.arrow = arrow;
                row.appendChild(arrow);
                var icon = document.createElement('span');
                icon.className = 'mg-doc-icon';
                icon.innerHTML = ICON_FOLDER;
                row.appendChild(icon);
            }
            var label = document.createElement('span');
            label.className = 'mg-doc-label';
            label.textContent = opts.labelText || '';
            row.appendChild(label);
            if (kind === 'api' && opts.path) {
                var pathSpan = document.createElement('span');
                pathSpan.className = 'mg-doc-path';
                pathSpan.textContent = '(' + opts.path + ')';
                row.appendChild(pathSpan);
            }
            row.onclick = function (e) {
                if (e.target && e.target.closest && e.target.closest('.mg-doc-cb')) {
                    return;
                }
                ctrl.input.click();
            };
            li.appendChild(row);
            node.el = li;
            node.row = row;
            if (kind !== 'api') {
                var childrenEl = document.createElement('ul');
                childrenEl.className = 'mg-doc-children';
                li.appendChild(childrenEl);
                node.childrenEl = childrenEl;
            }
            return node;
        }

        function applyOpenState(node, expandAll) {
            if (!node) {
                return;
            }
            var open = node.opened || expandAll;
            if (node.arrow) {
                node.arrow.className = 'mg-doc-arrow' + (open ? '' : ' mg-doc-arrow-collapsed');
            }
            if (node.childrenEl) {
                node.childrenEl.style.display = open ? '' : 'none';
            }
            for (var i = 0; i < node.children.length; i++) {
                applyOpenState(node.children[i], expandAll);
            }
        }

        // 挂载子节点：虚拟根节点无 childrenEl，跳过 DOM 挂载（其子节点稍后直接挂到 treeEl）
        function attachNode(parentNode, node) {
            parentNode.children.push(node);
            if (parentNode.childrenEl) {
                parentNode.childrenEl.appendChild(node.el);
            }
            return node;
        }

        function appendApiNodes(parentNode, apis) {
            if (!apis) {
                return;
            }
            for (var i = 0; i < apis.length; i++) {
                var api = apis[i];
                attachNode(parentNode, makeNode('api', {
                    depth: parentNode.depth + 1,
                    parent: parentNode,
                    api: api,
                    hay: lowerHay([api.method, api.url || '', api.path || '', api.name || '']),
                    labelText: api.name || '',
                    path: api.url || api.path || ''
                }));
            }
        }

        function appendGroupNode(parentNode, group) {
            if (!group) {
                return;
            }
            var groupNode = attachNode(parentNode, makeNode('group', {
                depth: parentNode.depth + 1,
                parent: parentNode,
                group: group,
                hay: lowerHay([group.name, group.path || '']),
                labelText: group.name || ''
            }));
            // 与左侧资源树排序一致：子分组（文件夹）在前，分组内接口在后
            if (group.children) {
                for (var i = 0; i < group.children.length; i++) {
                    appendGroupNode(groupNode, group.children[i]);
                }
            }
            appendApiNodes(groupNode, group.apis);
        }

        // 虚拟根节点：不渲染原生弹窗的「接口」根层，也不创建 DOM，仅作为顶层分组与根级接口的挂载容器；
        // 顶层顺序与左侧资源树一致：分组在前、接口在后
        var rootNode = {
            kind: 'root',
            depth: -1,
            parent: null,
            hay: '',
            children: [],
            el: null,
            row: null,
            childrenEl: null,
            arrow: null,
            ctrl: null
        };
        if (tree.groups) {
            for (var gi = 0; gi < tree.groups.length; gi++) {
                appendGroupNode(rootNode, tree.groups[gi]);
            }
        }
        appendApiNodes(rootNode, tree.rootApis);
        var treeEl = document.createElement('ul');
        treeEl.className = 'mg-doc-tree';
        for (var ci = 0; ci < rootNode.children.length; ci++) {
            treeEl.appendChild(rootNode.children[ci].el);
        }
        list.appendChild(treeEl);
        if (rootNode.children.length === 0) {
            var none = document.createElement('div');
            none.className = 'mg-doc-empty';
            none.textContent = '暂无可导出的接口';
            list.appendChild(none);
        }
        var emptyTip = document.createElement('div');
        emptyTip.className = 'mg-doc-empty';
        emptyTip.textContent = '未找到匹配的接口或分组';
        emptyTip.style.display = 'none';
        list.appendChild(emptyTip);
        box.appendChild(list);
        applyOpenState(rootNode, false);

        var searchActive = false;
        // 模糊搜索：空格分隔多个关键词，全部命中才显示（不区分大小写）；
        // 分组自身命中时其下接口与子分组全部显示，否则仅显示命中项及其祖先分组；搜索时自动展开命中分支
        function applyFilter() {
            var raw = (searchInput.value || '').replace(/^\s+|\s+$/g, '').toLowerCase();
            var parts = raw ? raw.split(/\s+/) : [];
            searchActive = parts.length > 0;
            function match(hay) {
                for (var i = 0; i < parts.length; i++) {
                    if (hay.indexOf(parts[i]) === -1) {
                        return false;
                    }
                }
                return true;
            }
            if (rootNode.children.length === 0) {
                emptyTip.style.display = 'none';
                return;
            }
            function filterNode(node, inheritedMatch) {
                var ownMatch = node.kind !== 'root'
                    && (inheritedMatch || !searchActive || match(node.hay));
                var show = ownMatch;
                for (var i = 0; i < node.children.length; i++) {
                    if (filterNode(node.children[i], ownMatch)) {
                        show = true;
                    }
                }
                if (node.el) {
                    node.el.style.display = show ? '' : 'none';
                }
                return show;
            }
            var anyVisible = filterNode(rootNode, false);
            applyOpenState(rootNode, searchActive);
            emptyTip.style.display = anyVisible ? 'none' : '';
        }
        searchInput.oninput = applyFilter;
        applyFilter();

        // 递归刷新整棵树勾选状态（先子后父），selectedGroups 由 refreshNodeState 自动维护
        function refreshTreeStates(node) {
            if (node.kind === 'api') {
                refreshNodeState(node);
                return;
            }
            for (var i = 0; i < node.children.length; i++) {
                refreshTreeStates(node.children[i]);
            }
            refreshNodeState(node);
        }

        // 按最近 days 天内修改时间自动勾选接口：清空现有勾选后重新应用
        function autoSelectRecent(days) {
            var threshold = Date.now() - days * 24 * 60 * 60 * 1000;
            selectedIds = {};
            selectedGroups = {};
            var apiNodes = collectApiNodes(rootNode, []);
            var matched = 0;
            for (var i = 0; i < apiNodes.length; i++) {
                var api = apiNodes[i].api || {};
                var updateTime = Number(api.updateTime || 0);
                if (updateTime > 0 && updateTime >= threshold) {
                    selectedIds[api.id] = true;
                    matched++;
                }
            }
            refreshTreeStates(rootNode);
            autoTip.textContent = matched > 0
                ? '已自动勾选最近 ' + days + ' 天内修改的 ' + matched + ' 个接口'
                : '最近 ' + days + ' 天内没有修改的接口';
        }

        var autoDays = 7;
        function applyAutoDays() {
            var raw = autoDaysInput.value == null ? '' : String(autoDaysInput.value).replace(/^\s+|\s+$/g, '');
            var days = parseInt(raw, 10);
            if (!days || days < 1) {
                showToast('请输入大于 0 的天数', true);
                autoDaysInput.value = String(autoDays);
                autoDaysInput.focus();
                return;
            }
            if (days > 3650) {
                days = 3650;
                autoDaysInput.value = '3650';
            }
            autoDays = days;
            autoSelectRecent(days);
        }
        autoDaysInput.onchange = applyAutoDays;
        autoDaysInput.onkeydown = function (e) {
            if (e.key === 'Enter' || e.keyCode === 13) {
                applyAutoDays();
            }
        };
        autoApplyBtn.onclick = applyAutoDays;
        // 打开面板时默认勾选最近 7 天内修改的接口
        autoSelectRecent(autoDays);

        var footer = document.createElement('div');
        footer.className = 'mg-doc-footer';
        var cancelBtn = document.createElement('button');
        cancelBtn.type = 'button';
        cancelBtn.className = 'mg-doc-btn';
        cancelBtn.textContent = '取消';
        var exportBtn = document.createElement('button');
        exportBtn.type = 'button';
        exportBtn.className = 'mg-doc-btn mg-doc-btn-primary';
        exportBtn.textContent = '导出 Markdown';
        function close() {
            if (mask.parentElement) {
                mask.parentElement.removeChild(mask);
            }
            if (box.parentElement) {
                box.parentElement.removeChild(box);
            }
        }
        cancelBtn.onclick = close;
        exportBtn.onclick = function () {
            var ids = [];
            for (var k in selectedIds) {
                if (Object.prototype.hasOwnProperty.call(selectedIds, k)) {
                    ids.push(k);
                }
            }
            var groupIds = [];
            for (var gk in selectedGroups) {
                if (Object.prototype.hasOwnProperty.call(selectedGroups, gk)) {
                    groupIds.push(gk);
                }
            }
            exportBtn.disabled = true;
            exportBtn.textContent = '导出中...';
            fetch('../git-sync/doc/export', {
                method: 'POST',
                headers: {
                    'Magic-Token': getMagicToken(),
                    'Content-Type': 'application/json;charset=UTF-8'
                },
                body: JSON.stringify({
                    ids: ids,
                    groupIds: groupIds
                })
            }).then(function (resp) {
                return resp.json();
            }).then(function (data) {
                exportBtn.disabled = false;
                exportBtn.textContent = '导出 Markdown';
                if (!data || data.code !== 200 || !data.data) {
                    showToast((data && data.message) ? data.message : '导出失败', true);
                    return;
                }
                downloadText(data.data.filename || 'magic-api-docs.md', data.data.content || '');
                showToast(data.message || '文档导出成功', false);
                close();
            }).catch(function (err) {
                exportBtn.disabled = false;
                exportBtn.textContent = '导出 Markdown';
                showToast('导出请求失败：' + err.message, true);
            });
        };
        footer.appendChild(cancelBtn);
        footer.appendChild(exportBtn);
        box.appendChild(footer);
        overlayHost.appendChild(mask);
        overlayHost.appendChild(box);
        searchInput.focus();
    }

    // ===================== 代码修改历史与回退（基于 Git 提交） =====================
    // 设计说明：不新增数据库表存储接口修改记录，而是直接以 Git 提交历史作为版本库：
    // Git 已按提交完整保存每个脚本文件（对象去重 + 压缩），重复建表会带来大量冗余数据、
    // 双写不一致以及保存链路额外开销；回退采用“读取目标提交版本 → 覆盖工作区 →
    // 生成一条新提交并推送”的方式，不改写历史、可再次回退。
    function openHistoryPanel() {
        if (historyPanelOpen || docPanelOpen) {
            return;
        }
        hideTip();
        // 多标签场景：切换顶部已打开接口标签时不会重新请求详情，打开历史前按当前选中标签同步接口信息
        syncCurrentApiFromTabs();
        showHistoryPanel();
    }

    // 时间戳格式化为 yyyy-MM-dd HH:mm:ss
    function formatHistoryTime(millis) {
        var d = new Date(Number(millis) || 0);
        function pad(n) {
            return n < 10 ? '0' + n : '' + n;
        }
        return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
            + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
    }

    // 携带登录令牌请求 JSON（与编辑器其余请求一致，统一使用 Magic-Token）
    function historyFetchJson(url, options) {
        var opts = options || {};
        var headers = {};
        var origin = opts.headers || {};
        for (var hk in origin) {
            if (Object.prototype.hasOwnProperty.call(origin, hk)) {
                headers[hk] = origin[hk];
            }
        }
        headers['Magic-Token'] = getMagicToken();
        opts.headers = headers;
        return fetch(url, opts).then(function (resp) {
            return resp.json();
        });
    }

    // 渲染行级 diff 到容器（复用冲突面板 diff 样式：+ 新增行绿底、- 删除行红底）
    function renderHistoryDiff(container, diff, note) {
        container.innerHTML = '';
        if (note) {
            var noteEl = document.createElement('div');
            noteEl.className = 'mg-hist-diff-note';
            noteEl.textContent = note;
            container.appendChild(noteEl);
        }
        if (!diff) {
            return;
        }
        var rows = diff.rows || [];
        var frag = document.createDocumentFragment();
        for (var i = 0; i < rows.length; i++) {
            var r = rows[i];
            var line = document.createElement('div');
            line.className = 'mg-dlg-diff-line' + (r.t === 'add' ? ' mg-dlg-diff-add' : '')
                + (r.t === 'del' ? ' mg-dlg-diff-del' : '');
            var ln = document.createElement('span');
            ln.className = 'mg-dlg-ln';
            ln.textContent = r.t === 'add' ? (r.newNum == null ? '' : String(r.newNum))
                : (r.oldNum == null ? '' : String(r.oldNum));
            var code = document.createElement('span');
            code.className = 'mg-dlg-code';
            code.textContent = (r.t === 'add' ? '+ ' : (r.t === 'del' ? '- ' : '  ')) + (r.text == null ? '' : r.text);
            line.appendChild(ln);
            line.appendChild(code);
            frag.appendChild(line);
        }
        container.appendChild(frag);
    }

    function showHistoryPanel() {
        ensureOverlayStyle();
        historyPanelOpen = true;
        syncCurrentApiFromTabs();
        var overlayHost = editorOverlayHost();
        var openedApi = currentApi && currentApi.id ? {
            id: String(currentApi.id),
            name: currentApi.name || '',
            path: currentApi.path || '',
            method: currentApi.method || ''
        } : null;
        var apiLabel = openedApi
            ? ((openedApi.method ? openedApi.method + ' ' : '') + (openedApi.path || openedApi.name || openedApi.id))
            : '';
        var state = {
            scope: openedApi ? 'api' : 'all', // api=只看当前接口对应的仓库文件；all=仓库全部提交
            apiId: openedApi ? openedApi.id : '',
            file: '',
            keyword: '',
            page: 1,
            size: 20,
            commits: [],
            hasMore: false,
            loading: false,
            selectedId: '',
            selectedFile: '',
            detail: null,
            detailLoading: false,
            rollbacking: false
        };

        var mask = document.createElement('div');
        mask.className = 'mg-doc-mask';
        var box = document.createElement('div');
        box.className = 'mg-doc-box mg-hist-box';

        // 标题栏
        var head = document.createElement('div');
        head.className = 'mg-hist-head';
        var title = document.createElement('div');
        title.className = 'mg-hist-title';
        title.textContent = '代码修改历史与回退';
        var closeX = document.createElement('button');
        closeX.type = 'button';
        closeX.className = 'mg-hist-close';
        closeX.textContent = '×';
        closeX.title = '关闭';
        head.appendChild(title);
        head.appendChild(closeX);
        box.appendChild(head);

        // 工具栏：当前接口 / 全部提交 切换 + 关键词筛选 + 刷新
        var toolbar = document.createElement('div');
        toolbar.className = 'mg-hist-toolbar';
        var apiTab = document.createElement('button');
        apiTab.type = 'button';
        apiTab.className = 'mg-hist-tab';
        apiTab.textContent = '当前接口' + (openedApi && openedApi.name ? '：' + openedApi.name : '');
        if (openedApi) {
            apiTab.title = '只看当前接口（' + apiLabel + '）的提交';
        } else {
            apiTab.disabled = true;
            apiTab.title = '请先在左侧打开一个接口';
        }
        var allTab = document.createElement('button');
        allTab.type = 'button';
        allTab.className = 'mg-hist-tab';
        allTab.textContent = '全部提交';
        allTab.title = '显示当前分支的全部提交';
        var searchInput = document.createElement('input');
        searchInput.type = 'text';
        searchInput.className = 'mg-doc-input mg-hist-search';
        searchInput.placeholder = '搜索提交说明 / 提交人 / 提交 ID（回车）';
        var reloadBtn = document.createElement('button');
        reloadBtn.type = 'button';
        reloadBtn.className = 'mg-dlg-btn';
        reloadBtn.textContent = '刷新';
        toolbar.appendChild(apiTab);
        toolbar.appendChild(allTab);
        toolbar.appendChild(searchInput);
        toolbar.appendChild(reloadBtn);
        box.appendChild(toolbar);

        // 提示区（如当前接口未定位到提交文件时的降级提示）
        var notice = document.createElement('div');
        notice.className = 'mg-hist-notice';
        notice.style.display = 'none';
        box.appendChild(notice);

        // 主体：左侧提交列表 + 右侧提交详情
        var body = document.createElement('div');
        body.className = 'mg-hist-body';
        var left = document.createElement('div');
        left.className = 'mg-hist-left';
        var leftTitle = document.createElement('div');
        leftTitle.className = 'mg-conflict-side-title';
        leftTitle.textContent = '提交记录';
        var list = document.createElement('div');
        list.className = 'mg-hist-list';
        left.appendChild(leftTitle);
        left.appendChild(list);
        var right = document.createElement('div');
        right.className = 'mg-hist-right';
        body.appendChild(left);
        body.appendChild(right);
        box.appendChild(body);

        // 底部说明 + 关闭按钮
        var footer = document.createElement('div');
        footer.className = 'mg-doc-footer';
        var footHint = document.createElement('div');
        footHint.className = 'mg-hist-hint';
        footHint.textContent = '回退会生成新提交并推送，不改写历史；单文件仅支持 api/、function/、task/ 下的 .ms，全量回退要求本地无未提交修改。';
        var closeBtn = makeDialogBtn('关闭', false);
        footer.appendChild(footHint);
        footer.appendChild(closeBtn);
        box.appendChild(footer);

        // ---------- 面板内部逻辑 ----------
        function updateTabs() {
            if (state.scope === 'api') {
                apiTab.classList.add('mg-hist-tab-active');
                allTab.classList.remove('mg-hist-tab-active');
            } else {
                allTab.classList.add('mg-hist-tab-active');
                apiTab.classList.remove('mg-hist-tab-active');
            }
        }

        function setNotice(text) {
            if (text) {
                notice.textContent = text;
                notice.style.display = '';
            } else {
                notice.textContent = '';
                notice.style.display = 'none';
            }
        }

        function updateLeftTitle() {
            if (state.scope === 'api') {
                leftTitle.textContent = '提交记录（当前接口）';
                leftTitle.title = state.file || apiLabel || '';
            } else {
                leftTitle.textContent = '提交记录（全部）';
                leftTitle.title = '仓库当前分支的全部提交';
            }
        }

        function loadHistory(append) {
            if (state.loading) {
                return;
            }
            state.loading = true;
            if (!append) {
                state.page = 1;
                state.commits = [];
                state.selectedId = '';
                state.selectedFile = '';
                state.detail = null;
                state.detailLoading = false;
                if (state.scope === 'api') {
                    state.file = '';
                }
            }
            renderList();
            renderDetail();

            var params = 'page=' + state.page + '&size=' + state.size;
            if (state.keyword) {
                params += '&keyword=' + encodeURIComponent(state.keyword);
            }
            if (state.scope === 'api') {
                if (state.file) {
                    params += '&file=' + encodeURIComponent(state.file);
                } else {
                    params += '&apiId=' + encodeURIComponent(state.apiId);
                }
            }
            historyFetchJson('../git-sync/history?' + params, { method: 'GET' }).then(function (data) {
                state.loading = false;
                if (!data || data.code !== 200) {
                    showToast((data && data.message) ? data.message : '读取提交历史失败', true);
                    renderList();
                    return;
                }
                var page = data.data || {};
                if (state.scope === 'api' && !page.file) {
                    // 未能把当前接口定位到仓库文件（接口尚未提交或识别失败）：退回全部提交并提示
                    state.scope = 'all';
                    state.file = '';
                    updateTabs();
                    setNotice('未定位到当前接口的提交文件（可能尚未提交），已切换为全部提交');
                    loadHistory(false);
                    return;
                }
                if (state.scope === 'api' && page.file) {
                    state.file = page.file;
                }
                var incoming = page.commits || [];
                if (append) {
                    for (var i = 0; i < incoming.length; i++) {
                        state.commits.push(incoming[i]);
                    }
                } else {
                    state.commits = incoming;
                }
                state.hasMore = !!page.hasMore;
                state.page = (Number(page.page) || state.page) + 1;
                updateLeftTitle();
                renderList();
                if (!append && state.commits.length > 0) {
                    selectCommit(state.commits[0]);
                } else {
                    renderDetail();
                }
            }).catch(function (err) {
                state.loading = false;
                showToast('读取提交历史失败：' + err.message, true);
                renderList();
            });
        }

        function renderList() {
            list.innerHTML = '';
            if (state.loading && state.commits.length === 0) {
                var loadingEl = document.createElement('div');
                loadingEl.className = 'mg-doc-empty';
                loadingEl.textContent = '正在读取提交历史...';
                list.appendChild(loadingEl);
                return;
            }
            if (state.commits.length === 0) {
                var emptyEl = document.createElement('div');
                emptyEl.className = 'mg-doc-empty';
                emptyEl.textContent = '没有符合条件的提交记录';
                list.appendChild(emptyEl);
                return;
            }
            for (var i = 0; i < state.commits.length; i++) {
                (function (commit) {
                    var item = document.createElement('div');
                    item.className = 'mg-hist-item' + (commit.id === state.selectedId ? ' mg-hist-active' : '');
                    var subject = document.createElement('div');
                    subject.className = 'mg-hist-item-subject';
                    subject.textContent = commit.subject || '(无提交说明)';
                    item.appendChild(subject);
                    var meta = document.createElement('div');
                    meta.className = 'mg-hist-item-meta';
                    var idEl = document.createElement('span');
                    idEl.className = 'mg-hist-item-id';
                    idEl.textContent = commit.shortId || '';
                    var authorEl = document.createElement('span');
                    authorEl.textContent = commit.author || '';
                    var timeEl = document.createElement('span');
                    timeEl.textContent = formatHistoryTime(commit.time);
                    meta.appendChild(idEl);
                    meta.appendChild(authorEl);
                    meta.appendChild(timeEl);
                    item.appendChild(meta);
                    if (state.scope === 'api' && commit.fileExists === false) {
                        var delTag = document.createElement('span');
                        delTag.className = 'mg-hist-tag-del';
                        delTag.textContent = '此提交中该接口不存在';
                        item.appendChild(delTag);
                    }
                    item.onclick = function () {
                        selectCommit(commit);
                    };
                    list.appendChild(item);
                })(state.commits[i]);
            }
            if (state.hasMore) {
                var moreBtn = document.createElement('button');
                moreBtn.type = 'button';
                moreBtn.className = 'mg-dlg-btn mg-hist-more';
                moreBtn.textContent = state.loading ? '加载中...' : '加载更多';
                moreBtn.disabled = state.loading;
                moreBtn.onclick = function () {
                    loadHistory(true);
                };
                list.appendChild(moreBtn);
            }
        }

        function selectCommit(commit) {
            if (!commit) {
                return;
            }
            state.selectedId = commit.id;
            // 当前接口模式固定追踪该接口文件；全部提交模式需点击变更文件后再展示差异
            state.selectedFile = state.scope === 'api' ? state.file : '';
            renderList();
            loadCommitDetail(commit.id, state.selectedFile);
        }

        function loadCommitDetail(commitId, file) {
            if (!commitId) {
                return;
            }
            state.detail = null;
            state.detailLoading = true;
            renderDetail();
            var params = 'id=' + encodeURIComponent(commitId);
            if (file) {
                params += '&file=' + encodeURIComponent(file);
            }
            var expectFile = file || '';
            historyFetchJson('../git-sync/history/commit?' + params, { method: 'GET' }).then(function (data) {
                // 快速切换提交/文件时丢弃过期响应
                if (state.selectedId !== commitId || (state.selectedFile || '') !== expectFile) {
                    return;
                }
                state.detailLoading = false;
                if (!data || data.code !== 200) {
                    state.detail = { error: (data && data.message) ? data.message : '读取提交详情失败' };
                    renderDetail();
                    return;
                }
                state.detail = data.data || {};
                renderDetail();
            }).catch(function (err) {
                if (state.selectedId !== commitId || (state.selectedFile || '') !== expectFile) {
                    return;
                }
                state.detailLoading = false;
                state.detail = { error: '读取提交详情失败：' + err.message };
                renderDetail();
            });
        }

        function renderDetail() {
            right.innerHTML = '';
            if (!state.selectedId) {
                var tipEl = document.createElement('div');
                tipEl.className = 'mg-doc-empty';
                tipEl.textContent = state.loading ? '正在读取提交历史...' : '请选择左侧提交查看修改内容';
                right.appendChild(tipEl);
                return;
            }
            if (state.detailLoading && !state.detail) {
                var loadEl = document.createElement('div');
                loadEl.className = 'mg-doc-empty';
                loadEl.textContent = '正在读取提交详情...';
                right.appendChild(loadEl);
                return;
            }
            var detail = state.detail;
            if (!detail) {
                return;
            }
            if (detail.error) {
                var errEl = document.createElement('div');
                errEl.className = 'mg-dlg-error';
                errEl.textContent = detail.error;
                right.appendChild(errEl);
                return;
            }
            var commitInfo = detail.commit || {};
            var commitId = commitInfo.id || state.selectedId;
            var files = detail.files || [];
            var rev = detail.file || null;

            // 提交摘要
            var infoBox = document.createElement('div');
            infoBox.className = 'mg-hist-detail-head';
            var subjectEl = document.createElement('div');
            subjectEl.className = 'mg-hist-detail-subject';
            subjectEl.textContent = commitInfo.subject || '(无提交说明)';
            var metaEl = document.createElement('div');
            metaEl.className = 'mg-hist-detail-msg';
            metaEl.textContent = '提交：' + (commitInfo.id || '') + ' · 作者：' + (commitInfo.author || '')
                + ' · 时间：' + formatHistoryTime(commitInfo.time)
                + (commitInfo.message ? '\n' + commitInfo.message : '');
            infoBox.appendChild(subjectEl);
            infoBox.appendChild(metaEl);
            right.appendChild(infoBox);

            // 全量回退操作：把整个仓库恢复到该提交时的完整快照（不依赖选中单个文件）
            var fullRow = document.createElement('div');
            fullRow.className = 'mg-hist-full-rollback';
            var fullHint = document.createElement('div');
            fullHint.className = 'mg-hist-hint';
            fullHint.textContent = '将整个仓库恢复到该提交状态（之后的增删会被还原），生成新提交并推送，不改写历史。';
            var fullRollbackBtn = document.createElement('button');
            fullRollbackBtn.type = 'button';
            fullRollbackBtn.className = 'mg-dlg-btn mg-dlg-btn-danger mg-hist-rollback';
            fullRollbackBtn.textContent = state.rollbacking ? '回退中...' : ('全量回退到此版本（' + (commitInfo.shortId || '') + '）');
            fullRollbackBtn.disabled = state.rollbacking;
            fullRollbackBtn.onclick = function () {
                confirmRollbackAll(commitInfo);
            };
            fullRow.appendChild(fullHint);
            fullRow.appendChild(fullRollbackBtn);
            right.appendChild(fullRow);

            // 全部提交模式：展示变更文件列表（带类型徽标），点击文件查看其差异
            if (state.scope === 'all' && files.length > 0) {
                var filesBox = document.createElement('div');
                filesBox.className = 'mg-hist-files-box';
                var filesHead = document.createElement('div');
                filesHead.className = 'mg-hist-files-head';
                filesHead.textContent = '变更文件（' + files.length + '）';
                filesBox.appendChild(filesHead);
                var filesWrap = document.createElement('div');
                filesWrap.className = 'mg-hist-files';
                for (var fi = 0; fi < files.length; fi++) {
                    (function (f) {
                        var typeCode = 'M';
                        var typeLabel = '修改';
                        var typeClass = 'mod';
                        if (f.changeType === 'ADD') {
                            typeCode = 'A';
                            typeLabel = '新增';
                            typeClass = 'add';
                        } else if (f.changeType === 'DELETE') {
                            typeCode = 'D';
                            typeLabel = '删除';
                            typeClass = 'del';
                        } else if (f.changeType === 'RENAME') {
                            typeCode = 'R';
                            typeLabel = '重命名';
                            typeClass = 'ren';
                        } else if (f.changeType === 'COPY') {
                            typeCode = 'C';
                            typeLabel = '复制';
                            typeClass = 'ren';
                        }
                        var row = document.createElement('div');
                        row.className = 'mg-hist-file' + (state.selectedFile === f.path ? ' mg-hist-file-active' : '');
                        row.title = typeLabel + (f.rollbackable ? '（可回退）' : '（不可回退）')
                            + (f.oldPath ? '；原路径：' + f.oldPath : '');
                        var badge = document.createElement('span');
                        badge.className = 'mg-hist-file-badge mg-hist-badge-' + typeClass;
                        badge.textContent = typeCode;
                        var main = document.createElement('span');
                        main.className = 'mg-hist-file-main';
                        var pathEl = document.createElement('span');
                        pathEl.className = 'mg-hist-file-path';
                        pathEl.textContent = f.path;
                        pathEl.title = f.path;
                        main.appendChild(pathEl);
                        if (f.oldPath) {
                            var oldEl = document.createElement('span');
                            oldEl.className = 'mg-hist-file-old';
                            oldEl.textContent = '← ' + f.oldPath;
                            oldEl.title = f.oldPath;
                            main.appendChild(oldEl);
                        }
                        row.appendChild(badge);
                        row.appendChild(main);
                        if (f.rollbackable === false) {
                            var lock = document.createElement('span');
                            lock.className = 'mg-hist-file-lock';
                            lock.textContent = '不可回退';
                            row.appendChild(lock);
                        }
                        row.onclick = function () {
                            state.selectedFile = f.path;
                            loadCommitDetail(commitId, f.path);
                        };
                        filesWrap.appendChild(row);
                    })(files[fi]);
                }
                filesBox.appendChild(filesWrap);
                right.appendChild(filesBox);
            }

            if (!rev) {
                var pickEl = document.createElement('div');
                pickEl.className = 'mg-doc-empty';
                pickEl.textContent = files.length > 0
                    ? '点击上方变更文件查看差异与回退操作'
                    : '该提交没有变更文件';
                right.appendChild(pickEl);
                return;
            }

            // 文件差异：标题（文件名 + 行变更统计）
            var diffTitle = document.createElement('div');
            diffTitle.className = 'mg-hist-diff-title';
            var nameEl = document.createElement('span');
            nameEl.className = 'mg-hist-file-name';
            nameEl.textContent = rev.path || state.selectedFile;
            diffTitle.appendChild(nameEl);
            var diff = null;
            var diffNote = '';
            if (!rev.existsAtCommit) {
                diffNote = '该提交中不存在此文件，无法回退。';
            } else if (!rev.existsAtParent) {
                diff = computeDiff('', rev.content || '');
                diffNote = '该提交新建了此文件，以下为全部内容。';
            } else if (rev.previousContent === rev.content) {
                diffNote = '文件内容无变化（可能仅重命名或移动）。';
            } else {
                diff = computeDiff(rev.previousContent, rev.content);
                var statsEl = document.createElement('span');
                statsEl.className = 'mg-hist-diff-stats';
                statsEl.textContent = '+ ' + diff.added + ' 行 / - ' + diff.removed + ' 行';
                diffTitle.appendChild(statsEl);
            }
            right.appendChild(diffTitle);

            var diffBox = document.createElement('div');
            diffBox.className = 'mg-hist-diff';
            renderHistoryDiff(diffBox, diff, diffNote);
            right.appendChild(diffBox);

            // 回退说明 + 回退按钮
            var detailFooter = document.createElement('div');
            detailFooter.className = 'mg-hist-detail-footer';
            var hintEl = document.createElement('div');
            hintEl.className = 'mg-hist-hint';
            hintEl.textContent = (!rev.rollbackable && rev.rollbackHint) ? rev.rollbackHint
                : '仅回退该文件：生成新提交并推送，不改写历史。';
            var rollbackBtn = document.createElement('button');
            rollbackBtn.type = 'button';
            rollbackBtn.className = 'mg-dlg-btn mg-dlg-btn-danger mg-hist-rollback';
            rollbackBtn.textContent = state.rollbacking ? '回退中...' : ('回退到此版本（' + (commitInfo.shortId || '') + '）');
            rollbackBtn.disabled = state.rollbacking || !rev.rollbackable;
            rollbackBtn.onclick = function () {
                confirmRollback(commitInfo, rev);
            };
            detailFooter.appendChild(hintEl);
            detailFooter.appendChild(rollbackBtn);
            right.appendChild(detailFooter);
        }

        function rollbackFileApiName(targetFile) {
            var path = String(targetFile || '');
            var idx = path.lastIndexOf('/');
            var name = idx >= 0 ? path.substring(idx + 1) : path;
            if (/\.ms$/i.test(name)) {
                name = name.substring(0, name.length - 3);
            }
            return name;
        }

        // 定位被回退文件对应的接口 id：当前接口模式直接取当前接口；全部提交模式按文件名（接口名）唯一匹配
        function resolveRollbackApiId(targetFile) {
            if (state.scope === 'api' && currentApi && currentApi.id) {
                return String(currentApi.id);
            }
            var name = rollbackFileApiName(targetFile);
            if (!name) {
                return '';
            }
            if (currentApi && currentApi.id && currentApi.name === name) {
                return String(currentApi.id);
            }
            var list = apiInfoByName[name];
            if (list && list.length === 1 && list[0] && list[0].id) {
                return String(list[0].id);
            }
            return '';
        }

        // 读取当前已打开的标签 id 列表（保持原有顺序）
        function readOpenedTabIds() {
            var ids = [];
            try {
                var raw = window.localStorage.getItem('magic-recent_opened_tab');
                var stored = raw ? JSON.parse(raw) : [];
                if (stored && typeof stored.length === 'number') {
                    for (var i = 0; i < stored.length; i++) {
                        if (stored[i]) {
                            ids.push(String(stored[i]));
                        }
                    }
                }
            } catch (e) {
                // 解析失败时按空列表处理
            }
            return ids;
        }

        // 回退成功后刷新编辑器：保留当前已打开的标签（含接口/函数/任务），并把被回退接口放到最后使其刷新后激活
        function collectRollbackReloadIds(targetFile) {
            var ids = readOpenedTabIds();
            var targetId = resolveRollbackApiId(targetFile);
            if (targetId) {
                var filtered = [];
                for (var j = 0; j < ids.length; j++) {
                    if (ids[j] !== targetId) {
                        filtered.push(ids[j]);
                    }
                }
                filtered.push(targetId);
                ids = filtered;
            } else if (ids.length === 0 && currentApi && currentApi.id) {
                ids.push(String(currentApi.id));
            }
            return ids;
        }

        // 全量回退成功后刷新编辑器：保留当前已打开的全部标签与顺序；无记录时保留当前接口
        function collectCurrentReloadIds() {
            var ids = readOpenedTabIds();
            if (ids.length === 0 && currentApi && currentApi.id) {
                ids.push(String(currentApi.id));
            }
            return ids;
        }

        function confirmRollback(commitInfo, rev) {
            if (state.rollbacking || !rev || !rev.rollbackable) {
                return;
            }
            var commitId = commitInfo.id || state.selectedId;
            var shortId = commitInfo.shortId || (commitId.length > 7 ? commitId.substring(0, 7) : commitId);
            var targetFile = rev.path || state.selectedFile;
            var confirmText = '回退到提交 ' + shortId + '？\n\n' + targetFile
                + '\n\n将生成新提交并推送（不改写历史）；该文件有未提交修改时会被拒绝。';
            showConfirmDialog(confirmText, function () {
                state.rollbacking = true;
                renderDetail();
                historyFetchJson('../git-sync/rollback', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json;charset=UTF-8' },
                    body: JSON.stringify({ commitId: commitId, file: targetFile, message: '' })
                }).then(function (data) {
                    state.rollbacking = false;
                    if (data && data.code === 200) {
                        var reloadIds = collectRollbackReloadIds(targetFile);
                        var newShortId = data.data && data.data.shortId ? String(data.data.shortId) : '';
                        var rolledTo = (data.data && data.data.rolledBackToShortId)
                            ? String(data.data.rolledBackToShortId) : shortId;
                        close();
                        showConfirmDialog('回退成功：当前为提交 ' + rolledTo
                            + (newShortId ? '（新提交 ' + newShortId + '）' : '') + '\n立即刷新编辑器？未保存的修改会丢失。', function () {
                            try {
                                window.localStorage.setItem('magic-recent_opened_tab', JSON.stringify(reloadIds));
                            } catch (e) {
                                // 存储不可用时直接刷新
                            }
                            window.location.reload();
                        }, function () {
                            showToast('已回退，稍后手动刷新页面即可', false);
                        });
                        return;
                    }
                    showToast((data && data.message) ? data.message : '回退失败', true);
                    renderDetail();
                }).catch(function (err) {
                    state.rollbacking = false;
                    showToast('回退请求失败：' + err.message, true);
                    renderDetail();
                });
            });
        }

        function confirmRollbackAll(commitInfo) {
            if (state.rollbacking) {
                return;
            }
            var commitId = commitInfo.id || state.selectedId;
            var shortId = commitInfo.shortId || (commitId.length > 7 ? commitId.substring(0, 7) : commitId);
            var confirmText = '全量回退到提交 ' + shortId + '？\n\n'
                + '整个仓库将恢复到该提交状态，之后的文件增删会被还原。'
                + '将生成新提交并推送（不改写历史）；存在未提交修改时会被拒绝。';
            showConfirmDialog(confirmText, function () {
                state.rollbacking = true;
                renderDetail();
                historyFetchJson('../git-sync/rollback', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json;charset=UTF-8' },
                    body: JSON.stringify({ commitId: commitId, message: '' })
                }).then(function (data) {
                    state.rollbacking = false;
                    if (data && data.code === 200) {
                        var reloadIds = collectCurrentReloadIds();
                        var newShortId = data.data && data.data.shortId ? String(data.data.shortId) : '';
                        var rolledTo = (data.data && data.data.rolledBackToShortId)
                            ? String(data.data.rolledBackToShortId) : shortId;
                        var changedCount = (data.data && data.data.files) ? data.data.files.length : 0;
                        close();
                        showConfirmDialog('全量回退成功：当前为提交 ' + rolledTo
                            + '（' + changedCount + ' 个文件变更' + (newShortId ? '，新提交 ' + newShortId : '') + '）'
                            + '\n立即刷新编辑器？未保存的修改会丢失。', function () {
                            try {
                                window.localStorage.setItem('magic-recent_opened_tab', JSON.stringify(reloadIds));
                            } catch (e) {
                                // 存储不可用时直接刷新
                            }
                            window.location.reload();
                        }, function () {
                            showToast('已全量回退，稍后手动刷新页面即可', false);
                        });
                        return;
                    }
                    showToast((data && data.message) ? data.message : '全量回退失败', true);
                    renderDetail();
                }).catch(function (err) {
                    state.rollbacking = false;
                    showToast('全量回退请求失败：' + err.message, true);
                    renderDetail();
                });
            });
        }

        function onKey(e) {
            if (e.key === 'Escape' || e.keyCode === 27) {
                // 二次确认弹窗打开时，Esc 不关闭主面板
                if (document.querySelector('.mg-dlg-mask')) {
                    return;
                }
                close();
            }
        }

        function close() {
            if (!historyPanelOpen) {
                return;
            }
            historyPanelOpen = false;
            document.removeEventListener('keydown', onKey);
            if (mask.parentElement) {
                mask.parentElement.removeChild(mask);
            }
            if (box.parentElement) {
                box.parentElement.removeChild(box);
            }
        }

        apiTab.onclick = function () {
            if (!openedApi || state.scope === 'api') {
                return;
            }
            state.scope = 'api';
            state.apiId = openedApi.id;
            state.file = '';
            setNotice('');
            updateTabs();
            loadHistory(false);
        };
        allTab.onclick = function () {
            if (state.scope === 'all') {
                return;
            }
            state.scope = 'all';
            state.file = '';
            setNotice('');
            updateTabs();
            loadHistory(false);
        };
        searchInput.onkeydown = function (e) {
            if (e.key === 'Enter' || e.keyCode === 13) {
                state.keyword = (searchInput.value || '').replace(/^\s+|\s+$/g, '');
                setNotice('');
                loadHistory(false);
            }
        };
        searchInput.oninput = function () {
            // 清空关键词时自动恢复完整列表
            var kw = (searchInput.value || '').replace(/^\s+|\s+$/g, '');
            if (!kw && state.keyword) {
                state.keyword = '';
                loadHistory(false);
            }
        };
        reloadBtn.onclick = function () {
            state.keyword = (searchInput.value || '').replace(/^\s+|\s+$/g, '');
            setNotice('');
            loadHistory(false);
        };
        closeX.onclick = close;
        closeBtn.onclick = close;
        mask.onclick = close;
        document.addEventListener('keydown', onKey);

        overlayHost.appendChild(mask);
        overlayHost.appendChild(box);
        updateTabs();
        renderList();
        renderDetail();
        loadHistory(false);
    }

    function downloadText(filename, content) {
        try {
            var blob = new Blob([content], { type: 'text/markdown;charset=utf-8' });
            var url = URL.createObjectURL(blob);
            var a = document.createElement('a');
            a.href = url;
            a.download = filename;
            a.style.display = 'none';
            document.body.appendChild(a);
            a.click();
            setTimeout(function () {
                if (a.parentElement) {
                    document.body.removeChild(a);
                }
                URL.revokeObjectURL(url);
            }, 200);
        } catch (e) {
            showToast('下载文档失败：' + e.message, true);
        }
    }

    // ===================== 同步/提交逻辑 =====================
    // 页面位于 /magic/web/ 下，相对路径 ../git-sync、../git-commit 解析为 /magic/git-sync、/magic/git-commit；
    // Magic-Token 为编辑器统一登录态请求头，后端与内置 /reload 同一套校验
    function doSync() {
        if (syncing) {
            return;
        }
        syncing = true;
        hideTip();
        if (btn) {
            btn.style.color = '#0075ff';
            btn.title = '拉取中...';
            btn.dataset.tip = '拉取中...';
        }
        fetch('../git-sync', {
            method: 'POST',
            headers: { 'Magic-Token': getMagicToken() }
        }).then(function (resp) {
            return resp.json();
        }).then(function (data) {
            var info = (data && data.data) || {};
            if (data && data.code === 200) {
                showToast(data.message, false);
                return;
            }
            if (data && data.code === 422) {
                // 拉取后加载前校验未通过，内存未重载，弹窗展示具体接口与原因
                showValidationDialog(data.message || '拉取的脚本校验未通过，未加载。请修复后重试。',
                    info.issues || [], info.forceLoadEnabled !== false);
                return;
            }
            if (data && data.code === 429) {
                // 其他同步正在进行
                showToast(data.message || '正在同步，请稍后重试', true);
                return;
            }
            if (data && data.code === 409) {
                if (info.status === 'CONFLICT' && info.conflict) {
                    // 本地提交与远端更新存在合并冲突：打开冲突处理面板逐个解决
                    handleMergeConflict(info.conflict, data.message);
                    return;
                }
                // 本地有未提交编辑器内容且远程有变更：提示先处理本地修改
                showAlertDialog('无法拉取', data.message || '本地有未提交修改且远端有新提交，请先处理本地修改');
                return;
            }
            showToast((data && data.message) ? data.message : '同步失败', true);
        }).catch(function (err) {
            showToast('同步请求失败：' + err.message, true);
        }).finally(function () {
            syncing = false;
            applyPullButtonState();
            checkRemoteStatus(true);
        });
    }

    function doCommit(message, files) {
        if (committing) {
            return;
        }
        committing = true;
        hideTip();
        var useSelected = !!(files && files.length > 0);
        var url = useSelected ? '../git-sync/commit-selected' : '../git-commit';
        var options;
        if (useSelected) {
            options = {
                method: 'POST',
                headers: {
                    'Magic-Token': getMagicToken(),
                    'Content-Type': 'application/json;charset=UTF-8'
                },
                body: JSON.stringify({ message: message, files: files })
            };
        } else {
            options = {
                method: 'POST',
                headers: {
                    'Magic-Token': getMagicToken(),
                    'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8'
                },
                body: 'message=' + encodeURIComponent(message)
            };
        }
        if (commitBtn) {
            commitBtn.style.color = '#0075ff';
            commitBtn.title = '提交中...';
        }
        fetch(url, options).then(function (resp) {
            return resp.json();
        }).then(function (data) {
            if (data && data.code === 409 && data.data && data.data.conflict) {
                // 提交后拉取时与远端更新冲突：打开合并冲突处理面板
                handleMergeConflict(data.data.conflict, data.message);
                checkRemoteStatus(true);
                return;
            }
            showToast(data.message || '提交完成', data.code !== 200);
            if (data && data.code === 200) {
                checkRemoteStatus(true);
            }
        }).catch(function (err) {
            showToast('提交请求失败：' + err.message, true);
        }).finally(function () {
            committing = false;
            if (commitBtn) {
                commitBtn.style.color = commitBtn.dataset.baseColor || '#707a86';
                commitBtn.title = COMMIT_TEXT;
            }
        });
    }

    // ===================== 远程变更检测（远端有新提交时拉取按钮变蓝，IDEA 风格） =====================
    var STATUS_MIN_INTERVAL = 5000;
    var STATUS_MAX_INTERVAL = 300000;

    function applyPullButtonState() {
        if (!btn) {
            return;
        }
        if (syncing) {
            btn.style.color = '#0075ff';
            btn.style.filter = '';
            btn.classList.remove('mg-has-remote');
            btn.dataset.tip = '拉取中...';
            btn.title = '拉取中...';
            return;
        }
        if (remoteState.hasRemoteChanges) {
            btn.style.color = '#0075ff';
            btn.style.filter = 'drop-shadow(0 0 3px rgba(0,117,255,.55))';
            btn.classList.add('mg-has-remote');
            var tipText = '远端有 ' + remoteState.behind + ' 个新提交';
            if (remoteState.changedFiles > 0) {
                tipText += '（' + remoteState.changedFiles + ' 个文件变更）';
            }
            tipText += '，点击拉取';
            btn.dataset.tip = tipText;
            btn.title = tipText;
            return;
        }
        btn.style.color = btn.dataset.baseColor || '#707a86';
        btn.style.filter = '';
        btn.classList.remove('mg-has-remote');
        btn.dataset.tip = BTN_TEXT;
        btn.title = BTN_TEXT;
    }

    function scheduleStatus(delay) {
        if (statusTimer) {
            clearTimeout(statusTimer);
            statusTimer = null;
        }
        var interval = delay == null ? remoteState.pollInterval : delay;
        if (!interval || interval < STATUS_MIN_INTERVAL) {
            interval = remoteState.pollInterval && remoteState.pollInterval >= STATUS_MIN_INTERVAL
                ? remoteState.pollInterval : 20000;
        }
        if (interval > STATUS_MAX_INTERVAL) {
            interval = STATUS_MAX_INTERVAL;
        }
        statusTimer = setTimeout(function () {
            statusTimer = null;
            checkRemoteStatus(false);
        }, interval);
    }

    function checkRemoteStatus(refresh) {
        if (statusChecking) {
            if (refresh) {
                statusPending = true;
            }
            return;
        }
        var token = getMagicToken();
        if (!token) {
            // 编辑器尚未写入登录态，稍后重试（避免未登录时发无效请求）
            scheduleStatus(5000);
            return;
        }
        statusChecking = true;
        var url = '../git-sync/status' + (refresh ? '?refresh=true' : '');
        fetch(url, {
            method: 'GET',
            headers: { 'Magic-Token': token }
        }).then(function (resp) {
            return resp.json();
        }).then(function (data) {
            if (data && data.code === 200 && data.data) {
                var d = data.data;
                remoteState.hasRemoteChanges = !!d.hasRemoteChanges;
                remoteState.behind = d.behind || 0;
                remoteState.changedFiles = d.changedFiles || 0;
                if (d.pollInterval) {
                    remoteState.pollInterval = Math.max(STATUS_MIN_INTERVAL, Math.min(d.pollInterval, STATUS_MAX_INTERVAL));
                }
                applyPullButtonState();
                if (d.error) {
                    console.log('[git-sync] 远程状态检测提示：' + d.error);
                    // 默认用户（admin）未配置等配置类提示只弹一次 toast，避免轮询重复打扰
                    if (d.error.indexOf('请先去配置用户') >= 0 && statusErrorShown !== d.error) {
                        statusErrorShown = d.error;
                        showToast(d.error, true);
                    }
                } else {
                    statusErrorShown = '';
                }
                if (d.enabled === false) {
                    // 后端已关闭状态检测，停止轮询
                    if (statusTimer) {
                        clearTimeout(statusTimer);
                        statusTimer = null;
                    }
                    return;
                }
                scheduleStatus(remoteState.pollInterval);
                return;
            }
            if (data && data.code === 401) {
                // 登录态失效：不再点亮按钮，放慢重试（重新登录后页面刷新会自动恢复）
                remoteState.hasRemoteChanges = false;
                applyPullButtonState();
                scheduleStatus(60000);
                return;
            }
            scheduleStatus(remoteState.pollInterval);
        }).catch(function () {
            // 网络波动不影响编辑器，保持上次状态并稍后重试
            scheduleStatus(remoteState.pollInterval);
        }).finally(function () {
            statusChecking = false;
            if (statusPending) {
                statusPending = false;
                checkRemoteStatus(true);
            }
        });
    }

    // ===================== 导出弹窗模糊搜索 =====================
    // 仅作用于编辑器原生「导出」弹窗（.magic-dialog 且标题含 导出/Export），
    // 通过 .magic-resource-choose 定位资源树并插入搜索框；推送等其它弹窗不受影响。
    function tryEnhanceExportDialog() {
        if (exportMarkedEl && document.body.contains(exportMarkedEl)
            && exportMarkedEl.querySelector('.magic-git-export-search')) {
            return;
        }
        var now = new Date().getTime();
        if (now - lastExportScan < 300) {
            if (!exportScanPending) {
                exportScanPending = true;
                setTimeout(function () {
                    exportScanPending = false;
                    tryEnhanceExportDialog();
                }, 320);
            }
            return;
        }
        lastExportScan = now;
        var chooses = document.querySelectorAll('.magic-dialog .magic-resource-choose');
        for (var i = 0; i < chooses.length; i++) {
            var choose = chooses[i];
            var dialog = choose.closest ? choose.closest('.magic-dialog') : null;
            if (!dialog || !elVisible(dialog)) {
                continue;
            }
            var header = dialog.querySelector('.magic-dialog-header');
            var titleText = header ? (header.textContent || '') : '';
            if (!/导出|export/i.test(titleText)) {
                continue;
            }
            if (!dialog.querySelector('.magic-git-export-search')) {
                injectExportSearch(dialog);
            }
            return;
        }
    }

    function splitKeywords(value) {
        var raw = String(value == null ? '' : value).replace(/^\s+|\s+$/g, '').toLowerCase();
        return raw ? raw.split(/\s+/) : [];
    }

    function injectExportSearch(dialog) {
        exportMarkedEl = dialog;
        ensureOverlayStyle();
        var body = dialog.querySelector('.magic-dialog-body') || dialog;
        var choose = dialog.querySelector('.magic-resource-choose');
        var wrap = document.createElement('div');
        wrap.className = 'magic-git-export-search';
        wrap.style.cssText = 'padding:6px 8px 0 8px;flex-shrink:0';
        var input = document.createElement('input');
        input.type = 'text';
        input.className = 'magic-git-export-search-input';
        input.placeholder = '搜索接口 / 函数 / 分组（空格分隔多关键词）';
        input.style.cssText = 'width:100%;height:26px;line-height:26px;box-sizing:border-box;padding:0 8px;margin:0;'
            + 'font-size:12px;outline:none;'
            + 'border:1px solid var(--input-border-color,#bdbdbd);border-radius:var(--input-border-radius,2px);'
            + 'background:var(--input-background-color,#fff);color:var(--main-color,#303133)';
        input.oninput = function () {
            filterExportRows(dialog, input.value);
        };
        var empty = document.createElement('div');
        empty.className = 'magic-git-export-empty';
        empty.textContent = '未找到匹配的接口或分组';
        empty.style.cssText = 'display:none;padding:8px 4px;font-size:12px;color:var(--header-default-color,#909399)';
        wrap.appendChild(input);
        wrap.appendChild(empty);
        // 按最近 N 天内修改时间自动勾选（默认 7 天，可修改天数后回车或点应用重新勾选）
        wrap.appendChild(injectExportAutoPick(dialog));
        if (choose && choose.parentElement === body) {
            body.insertBefore(wrap, choose);
        } else {
            body.insertBefore(wrap, body.firstChild);
        }
    }

    // 过滤导出弹窗内的资源树：命中项及其祖先分组可见；
    // 分组被折叠时先点箭头展开（原生树折叠的分组不渲染子节点）
    function filterExportRows(dialog, keyword) {
        dialog.__mgExportKeyword = keyword;
        if (dialog.__mgExportBusy) {
            return;
        }
        var tree = dialog.querySelector('.magic-tree');
        if (!tree) {
            return;
        }
        var parts = splitKeywords(dialog.__mgExportKeyword);
        var empty = dialog.querySelector('.magic-git-export-empty');
        if (!parts.length) {
            dialog.classList.remove('magic-git-export-searching');
            var all = tree.querySelectorAll('li');
            for (var i = 0; i < all.length; i++) {
                all[i].style.display = '';
            }
            if (empty) {
                empty.style.display = 'none';
            }
            return;
        }
        var arrows = tree.querySelectorAll('.magic-tree-item .magic-icon-arrow-right');
        if (arrows.length > 0) {
            dialog.__mgExportBusy = true;
            for (var a = 0; a < arrows.length; a++) {
                var arrowEl = arrows[a].parentElement || arrows[a];
                arrowEl.dispatchEvent(new MouseEvent('click', { bubbles: false, cancelable: true }));
            }
            // 展开由 Vue 异步重渲染，稍后处理嵌套折叠分组并应用过滤
            setTimeout(function () {
                dialog.__mgExportBusy = false;
                if (document.body.contains(dialog)) {
                    filterExportRows(dialog, dialog.__mgExportKeyword || '');
                }
            }, 30);
            return;
        }
        dialog.classList.add('magic-git-export-searching');
        var items = tree.querySelectorAll('li');
        var visible = [];
        function markVisible(li) {
            var cur = li;
            while (cur && cur.tagName === 'LI') {
                if (visible.indexOf(cur) === -1) {
                    visible.push(cur);
                }
                cur = cur.parentElement ? cur.parentElement.closest('li') : null;
            }
        }
        for (var j = 0; j < items.length; j++) {
            var li = items[j];
            var rowEl = null;
            for (var k = 0; k < li.children.length; k++) {
                var ch = li.children[k];
                if (ch.classList && ch.classList.contains('magic-tree-item')) {
                    rowEl = ch;
                    break;
                }
            }
            if (!rowEl) {
                continue;
            }
            var hay = (rowEl.textContent || '').toLowerCase();
            var hit = true;
            for (var p = 0; p < parts.length; p++) {
                if (hay.indexOf(parts[p]) === -1) {
                    hit = false;
                    break;
                }
            }
            if (hit) {
                markVisible(li);
            }
        }
        for (var x = 0; x < items.length; x++) {
            items[x].style.display = visible.indexOf(items[x]) === -1 ? 'none' : '';
        }
        if (empty) {
            empty.style.display = visible.length ? 'none' : '';
        }
    }

    // 导出弹窗自动勾选：按资源最后修改时间默认勾选最近 N 天内修改的文件
    // （默认 7 天，可修改天数后回车/失焦/点"应用"重新勾选；数据来自编辑器同源 resource 接口）
    function injectExportAutoPick(dialog) {
        var bar = document.createElement('div');
        bar.className = 'mg-doc-autopick';
        bar.style.margin = '6px 0 2px 0';
        var pre = document.createElement('span');
        pre.textContent = '自动勾选最近';
        var daysInput = document.createElement('input');
        daysInput.type = 'number';
        daysInput.min = '1';
        daysInput.step = '1';
        daysInput.value = '7';
        daysInput.className = 'mg-doc-autopick-input';
        daysInput.title = '输入天数后回车或点应用，按修改时间重新勾选';
        var post = document.createElement('span');
        post.textContent = '天内修改的文件';
        var applyBtn = document.createElement('button');
        applyBtn.type = 'button';
        applyBtn.className = 'mg-doc-btn';
        applyBtn.textContent = '应用';
        applyBtn.title = '按输入的天数重新自动勾选（会覆盖当前勾选）';
        var tipEl = document.createElement('span');
        tipEl.className = 'mg-doc-autopick-tip';
        bar.appendChild(pre);
        bar.appendChild(daysInput);
        bar.appendChild(post);
        bar.appendChild(applyBtn);
        bar.appendChild(tipEl);

        var currentDays = 7;
        var metaList = null;    // 资源元数据（name/path/method/updateTime），加载成功后缓存
        var serverTime = 0;     // resource 响应时间（毫秒）：作为"最近 N 天"基准，避免本机时钟偏差
        var metaPromise = null; // 资源元数据加载中时共享同一请求
        var runSeq = 0;         // 执行序号：连续调整天数或弹窗关闭时丢弃过期回调

        function setTip(text) {
            tipEl.textContent = text || '';
        }

        function loadResourceMeta() {
            if (!metaPromise) {
                metaPromise = fetch('resource', {
                    method: 'POST',
                    headers: { 'Magic-Token': getMagicToken() }
                }).then(function (resp) {
                    return resp.json();
                }).then(function (res) {
                    if (!res || !res.data) {
                        throw new Error((res && res.message) ? res.message : '读取资源失败');
                    }
                    metaList = collectExportResourceMeta(res.data);
                    serverTime = Number(res.timestamp || 0);
                    return metaList;
                });
                metaPromise.catch(function () {
                    // 失败后清空缓存，允许下次重试
                    metaPromise = null;
                });
            }
            return metaPromise;
        }

        function runAutoPick(days) {
            var seq = ++runSeq;
            setTip('正在自动勾选...');
            loadResourceMeta().then(function () {
                if (seq !== runSeq || !document.body.contains(dialog)) {
                    return;
                }
                // 折叠分组的子节点不在 DOM 中：先展开全部分组再勾选
                expandAllExportGroups(dialog, function () {
                    if (seq !== runSeq || !document.body.contains(dialog)) {
                        return;
                    }
                    var matched = applyExportAutoPick(dialog, metaList, serverTime, days);
                    setTip(matched > 0
                        ? '已自动勾选最近 ' + days + ' 天内修改的 ' + matched + ' 个文件'
                        : '最近 ' + days + ' 天内没有修改的文件');
                });
            }).catch(function (err) {
                if (seq !== runSeq || !document.body.contains(dialog)) {
                    return;
                }
                setTip('');
                showToast('读取修改时间失败：' + (err && err.message ? err.message : err), true);
            });
        }

        function applyDays() {
            var raw = daysInput.value == null ? '' : String(daysInput.value).replace(/^\s+|\s+$/g, '');
            var days = parseInt(raw, 10);
            if (!days || days < 1) {
                showToast('请输入大于 0 的天数', true);
                daysInput.value = String(currentDays);
                daysInput.focus();
                return;
            }
            if (days > 3650) {
                days = 3650;
                daysInput.value = '3650';
            }
            currentDays = days;
            runAutoPick(days);
        }
        daysInput.onchange = applyDays;
        daysInput.onkeydown = function (e) {
            if (e.key === 'Enter' || e.keyCode === 13) {
                applyDays();
            }
        };
        applyBtn.onclick = applyDays;
        // 打开弹窗时默认勾选最近 7 天内修改的文件
        runAutoPick(currentDays);

        return bar;
    }

    // 从 resource 接口响应（{type: {node, children}}）收集文件节点元数据：
    // 带 parentId 的为分组节点（递归子节点），文件节点需 id 非空（编辑器资源树会过滤掉无 id 的数据源节点）
    function collectExportResourceMeta(data) {
        var list = [];
        function walk(nodes, type) {
            if (!nodes || !nodes.length) {
                return;
            }
            for (var i = 0; i < nodes.length; i++) {
                var tn = nodes[i] || {};
                var node = tn.node || {};
                if (node.parentId !== undefined) {
                    walk(tn.children, type);
                } else if (node.id) {
                    list.push({
                        id: node.id,
                        type: type,
                        name: node.name == null ? '' : String(node.name),
                        path: node.path == null ? '' : String(node.path),
                        method: node.method == null ? '' : String(node.method),
                        updateTime: Number(node.updateTime || 0)
                    });
                }
            }
        }
        for (var type in data) {
            if (Object.prototype.hasOwnProperty.call(data, type) && data[type]) {
                walk(data[type].children, type);
            }
        }
        return list;
    }

    // 展开导出弹窗内所有折叠分组（原生树折叠时不渲染子节点），全部展开后回调
    function expandAllExportGroups(dialog, callback) {
        var rounds = 0;
        function step() {
            if (!document.body.contains(dialog)) {
                return;
            }
            var arrows = dialog.querySelectorAll('.magic-tree-item .magic-icon-arrow-right');
            if (arrows.length === 0 || rounds >= 50) {
                callback();
                return;
            }
            rounds++;
            for (var i = 0; i < arrows.length; i++) {
                var svgEl = arrows[i].parentElement || arrows[i];
                svgEl.dispatchEvent(new MouseEvent('click', { bubbles: false, cancelable: true }));
            }
            // 展开由 Vue 异步重渲染：等待 DOM 更新后再处理下一层折叠分组
            setTimeout(step, 40);
        }
        step();
    }

    // 读取导出弹窗内文件行（跳过带折叠箭头的分组行）：名称、路径、方法图标文字与勾选框
    function collectExportFileRows(dialog) {
        var rows = [];
        var items = dialog.querySelectorAll('.magic-tree li');
        for (var i = 0; i < items.length; i++) {
            var li = items[i];
            var rowEl = null;
            for (var k = 0; k < li.children.length; k++) {
                var ch = li.children[k];
                if (ch.classList && ch.classList.contains('magic-tree-item')) {
                    rowEl = ch;
                    break;
                }
            }
            if (!rowEl) {
                continue;
            }
            // 含展开/折叠箭头的行为分组行，只处理文件行
            if (rowEl.querySelector('.magic-icon-arrow-right, .magic-icon-arrow-bottom')) {
                continue;
            }
            var nameEl = null;
            var labels = rowEl.querySelectorAll('label');
            for (var l = 0; l < labels.length; l++) {
                if (labels[l].closest && labels[l].closest('.magic-checkbox')) {
                    continue;
                }
                nameEl = labels[l];
                break;
            }
            var pathEl = null;
            var spans = rowEl.querySelectorAll('span');
            for (var s = 0; s < spans.length; s++) {
                if (spans[s].closest && spans[s].closest('.magic-checkbox')) {
                    continue;
                }
                pathEl = spans[s];
                break;
            }
            var methodEl = rowEl.querySelector('svg text');
            var input = rowEl.querySelector('.magic-checkbox input[type="checkbox"]');
            rows.push({
                name: nameEl ? (nameEl.textContent || '') : '',
                pathText: pathEl ? (pathEl.textContent || '') : '',
                method: methodEl ? (methodEl.textContent || '') : '',
                input: input
            });
        }
        return rows;
    }

    // 归一化路径：去掉两侧括号与首尾空白、首尾斜杠，用于与 DOM 显示文本比较
    function normalizeExportPath(value) {
        var s = value == null ? '' : String(value).replace(/^\s+|\s+$/g, '');
        if (s.length >= 2 && s.charAt(0) === '(' && s.charAt(s.length - 1) === ')') {
            s = s.substring(1, s.length - 1).replace(/^\s+|\s+$/g, '');
        }
        s = s.replace(/^\/+/, '').replace(/\/+$/, '');
        return s;
    }

    // 归一化方法：编辑器方法图标把 DELETE 绘制为 DEL
    function normalizeExportMethod(value) {
        var s = value == null ? '' : String(value).replace(/^\s+|\s+$/g, '').toUpperCase();
        return s === 'DEL' ? 'DELETE' : s;
    }

    function isApiMethod(value) {
        return value === 'GET' || value === 'POST' || value === 'PUT' || value === 'DELETE'
            || value === 'PATCH' || value === 'HEAD' || value === 'OPTIONS';
    }

    // 按名称 + 路径 + 方法把 DOM 行匹配到资源元数据：
    // 接口方法行（GET/POST/DEL/PUT 文字图标）必须方法一致；Fn 图标行只匹配函数资源；
    // 其余非接口方法行（无方法文字图标的任务等）按名称 + 路径匹配
    function matchExportMeta(row, list) {
        var rowName = (row.name || '').replace(/^\s+|\s+$/g, '');
        var rowPath = normalizeExportPath(row.pathText);
        var rowMethod = normalizeExportMethod(row.method);
        var rowIsApi = isApiMethod(rowMethod);
        for (var i = 0; i < list.length; i++) {
            var meta = list[i];
            if ((meta.name || '').replace(/^\s+|\s+$/g, '') !== rowName) {
                continue;
            }
            if (normalizeExportPath(meta.path) !== rowPath) {
                continue;
            }
            if (rowIsApi) {
                // 同名同路径不同方法的接口互不混淆
                if (normalizeExportMethod(meta.method) === rowMethod) {
                    return meta;
                }
                continue;
            }
            if (rowMethod === 'FN' && meta.type !== 'function') {
                continue;
            }
            return meta;
        }
        return null;
    }

    // 清空导出弹窗当前勾选后，按最近 days 天内修改时间重新勾选文件（返回命中数量）
    function applyExportAutoPick(dialog, metaList, serverTime, days) {
        var base = serverTime > 0 ? serverTime : new Date().getTime();
        var threshold = base - days * 24 * 60 * 60 * 1000;
        var rows = collectExportFileRows(dialog);
        // 先取消所有已勾选文件：原生 checkbox 的 change 会触发组件级联重算分组状态与导出值
        for (var i = 0; i < rows.length; i++) {
            if (rows[i].input && rows[i].input.checked) {
                rows[i].input.click();
            }
        }
        var matched = 0;
        for (var j = 0; j < rows.length; j++) {
            var meta = matchExportMeta(rows[j], metaList);
            if (!meta || !meta.updateTime || meta.updateTime < threshold) {
                continue;
            }
            if (rows[j].input && !rows[j].input.checked) {
                rows[j].input.click();
            }
            matched++;
        }
        return matched;
    }

    // ===================== 启动 =====================
    // 延迟首次注入，等编辑器把工具栏渲染出来
    setTimeout(function () {
        ensureInjected();
        tryEnhanceExportDialog();
        // 启动后检测远端变更，之后按后端下发的间隔轮询（远端有新提交时拉取按钮变蓝）
        checkRemoteStatus(false);
    }, 500);
    // 页面切回前台时立即检测一次，及时把拉取按钮点亮
    document.addEventListener('visibilitychange', function () {
        if (!document.hidden) {
            checkRemoteStatus(false);
        }
    });
    // 编辑器（Monaco）会产生海量 DOM 变更，观察器回调必须节流，否则会拖慢页面
    var obTimer = null;
    var observer = new MutationObserver(function () {
        if (obTimer) {
            return;
        }
        obTimer = setTimeout(function () {
            obTimer = null;
            // 工具栏按钮丢失时补挂；同时检测新打开的导出弹窗并注入搜索框
            if (!(btn && btn.parentElement && commitBtn && commitBtn.parentElement && docBtn && docBtn.parentElement
                && historyBtn && historyBtn.parentElement)) {
                ensureInjected();
            }
            tryEnhanceExportDialog();
        }, 200);
    });
    observer.observe(document.body, { childList: true, subtree: true });

    console.log('[git-sync] magic-git-sync-editor.js 已加载（magic-api-git-sync-starter v2.0.0）');
})();
