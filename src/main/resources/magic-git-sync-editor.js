/**
 * MagicAPI Git 同步插件 - 编辑器注入脚本（magic-api-git-sync-starter）
 * 接入方式：magic-api.editor-config: classpath:magic-git-sync-editor.js
 * 编辑器页面加载时通过 /magic/web/config-js 执行本脚本。
 * 作用：
 *  1. MAGIC_EDITOR_CONFIG：编辑器官方配置项
 *  2. 注入"提交"与"拉取"两个按钮到顶部图标工具栏（登录后工具栏才渲染，天然满足登录后显示）。
 *     提交：弹出提交说明弹窗，确认后调用 /magic/git-commit 提交并推送；
 *     拉取：调用 /magic/git-sync 立即 git pull 并重新加载接口。
 *     定位策略：先按类名找工具栏容器，找不到则按视觉特征（页面上方的横向长条）识别；
 *     注入后自动检测可见性，不可见则固定定位到工具栏右端，保证可见。
 *     图标用自身 id 的专属 CSS 复刻工具栏原生图标的尺寸/悬停背景，
 *     鼠标悬停显示文字说明，操作中图标变蓝。
 *  3. 同步鉴权：复用编辑器登录态，从本地存储读取登录 token 放入 Magic-Token 请求头，
 *     与编辑器自身请求同一套校验，无需配置任何秘钥。
 *  4. 导出弹窗模糊搜索：检测到"导出"弹窗（magic-dialog）打开后，在内容区顶部自动注入搜索框，
 *     对接口、函数、分组等条目按关键词（空格分隔多个）实时过滤。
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
    var lastContainer = null;       // 缓存上次找到的容器，避免反复全页扫描
    var fixedMode = false;          // 容器内不可见时切换为固定定位
    var visibilityChecked = false;  // 可见性诊断只做一次
    var diagLogged = false;         // 诊断日志只打一次
    var lastExportScan = 0;    // 导出弹窗扫描节流（未打开弹窗时避免频繁全页扫描拖慢编辑器）
    var exportScanPending = false; // 被节流跳过时登记一次补偿扫描，防止弹窗打开后 DOM 安静导致注入丢失
    var exportMarkedEl = null;  // 已注入搜索框的弹窗实例，仍在页面上时直接跳过扫描
    var lastExportDiag = '';    // 诊断日志去重（同样的失败原因只打一次）

    // Git 拉取符号：向下箭头 + 底部托盘，细线描边风格（与工具栏原生图标线宽一致）
    // 注：编辑器全局 CSS 有 .magic-icon>*{fill:...} 规则，会覆盖 fill 表现属性，故用内联 style 保证着色正确
    var SYNC_PATHS = '<path d="M8 2 v7.5" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round"/>'
        + '<path d="M5 7 L8 10 L11 7" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round" stroke-linejoin="round"/>'
        + '<path d="M3.5 13.5 h9" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round"/>';

    // Git 提交符号：向上箭头（推送意象）+ 顶部托盘
    var COMMIT_PATHS = '<path d="M8 14 V6.5" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round"/>'
        + '<path d="M5 9 L8 6 L11 9" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round" stroke-linejoin="round"/>'
        + '<path d="M3.5 2.5 h9" style="fill:none;stroke:currentColor" stroke-width="1.2" stroke-linecap="round"/>';

    var BTN_TEXT = '拉取';
    var COMMIT_TEXT = '提交';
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
        styleEl.innerHTML = '#magic-git-sync-btn,#magic-git-commit-btn{display:inline-block;width:18px;height:24px;'
            + 'cursor:pointer;border-radius:3px;flex-shrink:0;vertical-align:middle}'
            + '#magic-git-sync-btn:hover,#magic-git-commit-btn:hover{background-color:var(--main-hover-icon-background-color,#f2f3f5)}';
        (document.head || document.body).appendChild(styleEl);
    }

    function showTipFor(target, text) {
        if (!target || syncing || committing || dialogShown) {
            return;
        }
        if (!tip) {
            tip = document.createElement('div');
            tip.style.cssText = 'position: fixed; z-index: 2147483647; padding: 4px 10px; background: #303133;'
                + ' color: #fff; font-size: 12px; border-radius: 4px; white-space: nowrap;'
                + ' box-shadow: 0 2px 8px rgba(0,0,0,.25); pointer-events: none;';
            document.body.appendChild(tip);
        }
        tip.innerText = text;
        tip.style.display = 'block';
        var r = target.getBoundingClientRect();
        tip.style.left = Math.max(4, r.left + r.width / 2 - tip.offsetWidth / 2) + 'px';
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
            if (icons[n].id !== 'magic-git-sync-btn' && icons[n].id !== 'magic-git-commit-btn') {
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
        el.onmouseover = function () { showTipFor(el, label); };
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
        if (target.id === 'magic-git-sync-btn' || target.id === 'magic-git-commit-btn') {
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
    }

    // 固定定位：紧贴在工具栏右端（提交在左，拉取在右）
    function placeFixed(rect) {
        removeBtns();
        var top = rect.top + Math.max(0, (rect.height - 22) / 2);
        commitBtn = buildButton(null, 'magic-git-commit-btn', COMMIT_PATHS, COMMIT_TEXT, showCommitDialog);
        commitBtn.style.cssText += ' position: fixed; z-index: 2147483647; top: ' + top + 'px; left: ' + (rect.right - 104) + 'px;';
        btn = buildButton(null, 'magic-git-sync-btn', SYNC_PATHS, BTN_TEXT, doSync);
        btn.style.cssText += ' position: fixed; z-index: 2147483647; top: ' + top + 'px; left: ' + (rect.right - 80) + 'px;';
        document.body.appendChild(commitBtn);
        document.body.appendChild(btn);
        console.log('[git-sync] 已切换为固定定位，位于工具栏右端');
    }

    // ===================== 注入（幂等，Vue 重渲染后自动补挂） =====================
    function ensureInjected() {
        if (btn && commitBtn && btn.parentElement && commitBtn.parentElement) {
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
        commitBtn = buildButton(found.el, 'magic-git-commit-btn', COMMIT_PATHS, COMMIT_TEXT, showCommitDialog);
        btn = buildButton(found.el, 'magic-git-sync-btn', SYNC_PATHS, BTN_TEXT, doSync);
        found.el.appendChild(commitBtn);
        found.el.appendChild(btn);
        lastContainer = found.el;
        console.log('[git-sync] 按钮已放入容器（' + found.by + '）');
        // 等布局稳定后按原生图标校准垂直位置
        setTimeout(function () {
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

    function makeDialogBtn(text, primary) {
        var b = document.createElement('button');
        b.innerText = text;
        b.style.cssText = 'margin-left:10px;padding:6px 16px;font-size:13px;border-radius:4px;cursor:pointer;'
            + 'border:1px solid ' + (primary ? '#409eff' : '#dcdfe6') + ';'
            + 'background:' + (primary ? '#409eff' : '#fff') + ';'
            + 'color:' + (primary ? '#fff' : '#606266') + ';';
        return b;
    }

    // 提交说明弹窗：遮罩 + 文本框 + 确认/取消；确认后调用提交接口
    function showCommitDialog() {
        if (dialogShown || committing) {
            return;
        }
        dialogShown = true;
        hideTip();

        var mask = document.createElement('div');
        mask.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;background:rgba(0,0,0,.35);z-index:2147483646;';

        var box = document.createElement('div');
        box.style.cssText = 'position:fixed;left:50%;top:50%;transform:translate(-50%,-50%);z-index:2147483647;'
            + 'width:420px;background:#fff;border-radius:6px;box-shadow:0 4px 16px rgba(0,0,0,.2);'
            + 'padding:18px 20px;box-sizing:border-box;';
        box.innerHTML = '<div style="font-size:14px;font-weight:600;color:#303133;margin-bottom:12px;">提交代码</div>';

        var textarea = document.createElement('textarea');
        textarea.placeholder = '请输入提交说明（必填）';
        textarea.style.cssText = 'width:100%;height:80px;resize:vertical;box-sizing:border-box;padding:8px;'
            + 'font-size:13px;border:1px solid #dcdfe6;border-radius:4px;outline:none;font-family:inherit;';
        box.appendChild(textarea);

        var footer = document.createElement('div');
        footer.style.cssText = 'text-align:right;margin-top:14px;';
        var cancelBtn = makeDialogBtn('取消', false);
        var okBtn = makeDialogBtn('提交', true);
        footer.appendChild(cancelBtn);
        footer.appendChild(okBtn);
        box.appendChild(footer);

        function close() {
            dialogShown = false;
            document.removeEventListener('keydown', onKey);
            if (mask.parentElement) {
                document.body.removeChild(mask);
            }
            if (box.parentElement) {
                document.body.removeChild(box);
            }
        }

        function onKey(e) {
            if (e.key === 'Escape') {
                close();
            }
        }

        mask.onclick = close;
        cancelBtn.onclick = close;
        okBtn.onclick = function () {
            var message = textarea.value.replace(/^\s+|\s+$/g, '');
            if (!message) {
                textarea.style.borderColor = '#f56c6c';
                textarea.focus();
                return;
            }
            close();
            doCommit(message);
        };
        document.addEventListener('keydown', onKey);
        document.body.appendChild(mask);
        document.body.appendChild(box);
        textarea.focus();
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
        btn.style.color = '#0075ff';
        btn.title = '拉取中...';
        fetch('../git-sync', {
            method: 'POST',
            headers: { 'Magic-Token': getMagicToken() }
        }).then(function (resp) {
            return resp.json();
        }).then(function (data) {
            showToast(data.message, data.code !== 200);
        }).catch(function (err) {
            showToast('同步请求失败：' + err.message, true);
        }).finally(function () {
            syncing = false;
            if (btn) {
                btn.style.color = btn.dataset.baseColor || '#707a86';
                btn.title = BTN_TEXT;
            }
        });
    }

    function doCommit(message) {
        if (committing) {
            return;
        }
        committing = true;
        hideTip();
        if (commitBtn) {
            commitBtn.style.color = '#0075ff';
            commitBtn.title = '提交中...';
        }
        fetch('../git-commit', {
            method: 'POST',
            headers: {
                'Magic-Token': getMagicToken(),
                'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8'
            },
            body: 'message=' + encodeURIComponent(message)
        }).then(function (resp) {
            return resp.json();
        }).then(function (data) {
            showToast(data.message || '提交完成', data.code !== 200);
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

    // ===================== 导出弹窗模糊搜索 =====================
    // 编辑器为自研 magic-* 组件（非 Element UI）：导出弹窗 = magic-dialog，条目列表 = magic-resource-choose，
    // 复选框 = magic-checkbox（内部原生 input 被 CSS 隐藏，宽高为 0）。
    // 因此可见性判定必须看 .magic-checkbox 容器而非 input 本身——这是此前版本扫不到任何复选框的根因。
    function tryEnhanceExportDialog() {
        // 已注入且搜索框还活着时无需再扫；若 Vue 重渲染把搜索框清掉了，恢复扫描自动补注入。
        // 未打开弹窗时扫描限频 1 秒一次，避免拖慢 Monaco 编辑器。
        if (exportMarkedEl && document.body.contains(exportMarkedEl)
            && exportMarkedEl.querySelector('.magic-git-export-search')) {
            return;
        }
        // 节流窗口缩短为 300ms：弹窗打开时能近乎即时注入；未开弹窗时全页扫描本身很快（无复选框），开销可控。
        // 被节流跳过时登记补偿扫描，保证最迟在节流窗口结束后一定执行，不依赖后续 DOM 变更。
        var now = Date.now();
        if (now - lastExportScan < 300) {
            if (!exportScanPending) {
                exportScanPending = true;
                setTimeout(function () {
                    exportScanPending = false;
                    tryEnhanceExportDialog();
                }, 300 - (now - lastExportScan) + 20);
            }
            return;
        }
        lastExportScan = now;
        var cbs = document.querySelectorAll('input[type="checkbox"]');
        var visibleCount = 0;
        for (var i = 0; i < cbs.length; i++) {
            var cb = cbs[i];
            // magic-checkbox 把原生 input 隐藏（宽高为 0），可见性以容器为准；其他场景退回 input 自身
            var holder = cb.closest('.magic-checkbox') || cb;
            if (!elVisible(holder)) {
                continue;
            }
            visibleCount++;
            var dialog = exportDialogFromCheckbox(cb);
            if (dialog && !dialog.querySelector('.magic-git-export-search')) {
                injectExportSearch(dialog);
                return;
            }
        }
        // 页面上明明有可见复选框却没定位到弹窗时输出诊断日志，便于排查（同一原因只打一次）
        if (visibleCount > 0) {
            var msg = '[git-sync] 未定位到导出弹窗：可见复选框=' + visibleCount + ' 个';
            if (lastExportDiag !== msg) {
                lastExportDiag = msg;
                console.warn(msg);
            }
        }
    }

    // 从复选框向上寻找导出弹窗容器：优先最近的 magic-dialog；
    // 兜底取最深的"小于视口且含≥2个复选框"的祖先，优先选含"导出"字样者（标题/底部按钮都在其中）。
    function exportDialogFromCheckbox(cb) {
        var md = cb.closest('.magic-dialog');
        if (md && window.getComputedStyle(md).display !== 'none') {
            return md;
        }
        var el = cb.parentElement;
        var best = null;
        var fallback = null;
        while (el && el !== document.body) {
            var r = el.getBoundingClientRect();
            var smallerThanViewport = r.width < window.innerWidth && r.height < window.innerHeight;
            var hasList = el.querySelectorAll('input[type="checkbox"]').length >= 2;
            if (smallerThanViewport && hasList) {
                if ((el.textContent || '').indexOf('导出') !== -1) {
                    if (!best) {
                        best = el;
                    }
                } else if (!fallback) {
                    fallback = el;
                }
            }
            el = el.parentElement;
        }
        var picked = best || fallback;
        if (picked && window.getComputedStyle(picked).display !== 'none') {
            return picked;
        }
        return null;
    }

    function injectExportSearch(dialog) {
        exportMarkedEl = dialog;
        // 插在内容区最顶部：优先进 magic-resource-choose（条目列表容器）顶部，
        // 即弹窗标题正下方、列表正上方位置（用户要求：导出页面最上面）
        var host = dialog.querySelector('.magic-resource-choose') || dialog;
        var wrap = document.createElement('div');
        wrap.className = 'magic-git-export-search';
        wrap.style.cssText = 'padding:4px 8px;';
        // 读取弹窗内容区的实际背景色，让搜索框背景与整体一致
        var dialogBg = window.getComputedStyle(dialog).backgroundColor || '';
        var hostBg = window.getComputedStyle(host).backgroundColor || '';
        var bgColor = hostBg && hostBg !== 'rgba(0, 0, 0, 0)' ? hostBg : (dialogBg && dialogBg !== 'rgba(0, 0, 0, 0)' ? dialogBg : 'transparent');
        // 根据背景明暗自动切换文字颜色：深色背景用浅色字，浅色背景用深色字
        var bgMatch = /rgba?\((\d+),\s*(\d+),\s*(\d+)/.exec(bgColor);
        var luminance = bgMatch ? (parseInt(bgMatch[1]) * 299 + parseInt(bgMatch[2]) * 587 + parseInt(bgMatch[3]) * 114) / 1000 : 128;
        var textColor = luminance < 128 ? '#e8eaed' : '#303133';
        var input = document.createElement('input');
        input.type = 'text';
        input.placeholder = '模糊搜索接口 / 函数 / 分组，可用空格分隔多个关键词';
        input.style.cssText = 'width:100%;box-sizing:border-box;padding:5px 8px;font-size:12px;'
            + 'border:1px solid #dcdfe6;border-radius:4px;outline:none;'
            + 'background-color:' + bgColor + ';color:' + textColor + ';';
        input.oninput = function () { filterExportRows(dialog, input.value); };
        wrap.appendChild(input);
        host.insertBefore(wrap, host.firstChild);
        console.log('[git-sync] 导出弹窗搜索框已注入，容器: ' + (host.className || host.tagName));
    }

    // 定位复选框所在的整行：优先树节点 li；否则向上爬到宽度足够的块级行；
    // 若爬到含多个复选框的容器（分组外壳）则退回原行，避免误隐藏整组
    function exportRowOf(cb, dialog) {
        var li = cb.closest('li');
        if (li && dialog.contains(li)) {
            return li;
        }
        var start = cb.closest('label') || cb.closest('.magic-checkbox') || cb.parentElement;
        var row = start;
        var guard = 0;
        while (row && row !== dialog && guard < 3) {
            if (row.offsetWidth >= dialog.offsetWidth * 0.5) {
                break;
            }
            row = row.parentElement;
            guard++;
        }
        if (row && row !== start && row.querySelectorAll('input[type="checkbox"]').length > 1) {
            row = start;
        }
        return row;
    }

    // 过滤：空格分隔的关键词必须全部命中（不区分大小写的子串匹配）；清空搜索恢复全部显示。
    // 树形列表（含分组，magic-tree 的 li 节点）时按树节点过滤：自身或任一后代条目命中即显示，
    // 否则隐藏整个节点；非树形结构时退化为按行隐藏。
    function filterExportRows(dialog, kw) {
        var parts = (kw || '').toLowerCase().split(/\s+/);
        var active = [];
        for (var s = 0; s < parts.length; s++) {
            if (parts[s]) {
                active.push(parts[s]);
            }
        }
        var cbs = dialog.querySelectorAll('input[type="checkbox"]');
        var matchedRows = [];
        for (var i = 0; i < cbs.length; i++) {
            var row = exportRowOf(cbs[i], dialog);
            if (!row || matchedRows.indexOf(row) !== -1) {
                continue;
            }
            if (active.length === 0) {
                row.style.display = '';
                continue;
            }
            var text = (row.textContent || '').toLowerCase();
            var match = true;
            for (var k = 0; k < active.length; k++) {
                if (text.indexOf(active[k]) === -1) {
                    match = false;
                    break;
                }
            }
            if (match) {
                matchedRows.push(row);
            }
        }
        if (active.length === 0) {
            // 清空搜索：恢复被本功能隐藏的节点（只动内联 display，不干扰折叠状态）
            var lis = dialog.querySelectorAll('li[style*="display: none"], li[style*="display:none"]');
            for (var h = 0; h < lis.length; h++) {
                lis[h].style.display = '';
            }
            return;
        }
        var treeNodes = dialog.querySelectorAll('li');
        if (treeNodes.length === 0) {
            // 非树形结构：未命中的行直接隐藏（命中的行已在上面保持显示）
            for (var r2 = 0; r2 < cbs.length; r2++) {
                var row2 = exportRowOf(cbs[r2], dialog);
                if (row2 && matchedRows.indexOf(row2) === -1) {
                    row2.style.display = 'none';
                }
            }
            return;
        }
        // 命中的行：自身及所有祖先节点标记为"有命中"，并保证可见；未标记的节点整体隐藏（含折叠的分组）
        var matchedSet = [];
        for (var m = 0; m < matchedRows.length; m++) {
            var node = matchedRows[m];
            while (node && dialog.contains(node) && matchedSet.indexOf(node) === -1) {
                matchedSet.push(node);
                node = node.parentElement ? node.parentElement.closest('li') : null;
            }
        }
        for (var n = 0; n < treeNodes.length; n++) {
            treeNodes[n].style.display = matchedSet.indexOf(treeNodes[n]) !== -1 ? '' : 'none';
        }
    }

    // ===================== 启动 =====================
    // 延迟首次注入，等编辑器把工具栏渲染出来；顺带检测已打开的导出弹窗（页面刚加载就有弹窗的极端情况）
    setTimeout(function () {
        ensureInjected();
        tryEnhanceExportDialog();
    }, 500);
    // 编辑器（Monaco）会产生海量 DOM 变更，观察器回调必须节流，否则会拖慢页面
    var obTimer = null;
    var observer = new MutationObserver(function () {
        if (obTimer) {
            return;
        }
        obTimer = setTimeout(function () {
            obTimer = null;
            // 工具栏按钮丢失时补挂；同时检测是否有新打开的"导出"弹窗需要注入搜索框
            if (!(btn && btn.parentElement && commitBtn && commitBtn.parentElement)) {
                ensureInjected();
            }
            tryEnhanceExportDialog();
        }, 200);
    });
    observer.observe(document.body, { childList: true, subtree: true });

    console.log('[git-sync] magic-git-sync-editor.js 已加载（magic-api-git-sync-starter v1.2.4）');
})();
