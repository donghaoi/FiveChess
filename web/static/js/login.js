/* login.html 页面脚本：登录/注册表单校验与请求、密码可见性切换与就地提示。 */
let url = getHttpUrl();

/* ===== 提交按钮的等待态 =====
   弱网或后端启动较慢时一次登录可能要等十几秒，期间必须让用户看到「在动」，
   否则会反复点击（重复登录会让两次签发的令牌互相顶掉）。
   - 按钮：禁用 + 转圈 + 文案变「登录中…」
   - 提示：5 秒后才出现（正常网速根本看不到），10 秒后换成更软的说法；
     阈值都是给「响应慢但最终会成功」的情形留余地，不是针对某个平台 */
var fcWaitTimers = {};

/* 提交请求的超时（毫秒）：正常服务器 1 秒内返回，30 秒足够覆盖弱网下的
   TLS 握手与 TCP 重传；超过就把按钮交还给用户，而不是无限等下去 */
var FC_SUBMIT_TIMEOUT = 30000;

function fcSetSubmitting(btnId, waitId, busy, busyText){
    var btn = document.getElementById(btnId);
    if(btn){
        var label = btn.querySelector('.fc-btn-text');
        if(busy){
            //首次进入等待态时记住原标题，恢复时用，避免写死文案与 HTML 不一致
            if(!btn.getAttribute('data-idle-text')){
                btn.setAttribute('data-idle-text', label ? label.textContent : '');
            }
            if(label){ label.textContent = busyText; }
            btn.classList.add('is-loading');
            btn.setAttribute('aria-busy', 'true');
            btn.disabled = true;
        }else{
            if(label){
                var idle = btn.getAttribute('data-idle-text');
                if(idle){ label.textContent = idle; }
            }
            btn.classList.remove('is-loading');
            btn.removeAttribute('aria-busy');
            btn.disabled = false;
        }
    }
    if(!waitId){ return; }
    var wait = document.getElementById(waitId);
    var textEl = wait ? wait.querySelector('.fc-wait-text') : null;
    var timers = fcWaitTimers[waitId];
    if(timers){
        clearTimeout(timers.slow);
        clearTimeout(timers.cold);
        delete fcWaitTimers[waitId];
    }
    //首次进入等待态时记住初始文案：5 秒、10 秒会把提示文字换掉两次，
    //恢复空闲态时必须还原，否则下一次慢请求一开始就直接显示上一轮的长等待文案
    if(busy && wait && textEl && wait.getAttribute('data-idle-tip') === null){
        wait.setAttribute('data-idle-tip', textEl.textContent);
    }
    if(!busy){
        if(wait){
            wait.classList.remove('show', 'is-cold');
            var idleTip = wait.getAttribute('data-idle-tip');
            if(idleTip !== null && textEl){ textEl.textContent = idleTip; }
        }
        return;
    }
    fcWaitTimers[waitId] = {
        slow: setTimeout(function(){
            if(!wait){ return; }
            wait.classList.remove('is-cold');
            if(textEl){ textEl.textContent = '网络较慢，正在等待服务器响应'; }
            wait.classList.add('show');
        }, 5000),
        cold: setTimeout(function(){
            if(!wait || !textEl){ return; }
            //\n 由 CSS 的 white-space: pre-line 渲染成换行，长句按语义断成两行。
            //末尾不写省略号：省略号统一交给 HTML 里的 .fc-dots 三个点做呼吸动画，
            //这样 5 秒和 10 秒两条文案的点是同一组 DOM，动画节奏完全一致、切换时不会跳
            textEl.textContent = '服务器还在努力赶路中，请再给它一点点时间，\n不要离开我，马上就好';
            wait.classList.add('is-cold');
        }, 10000)
    };
}

/* ===== 提交失败后的提示 =====
   axios 的 catch 覆盖范围很宽：断网、DNS 失败、连接被拒、被浏览器拦截（CORS / 混合内容）、
   以及所有非 2xx 的状态码（429 限流、502/503 后端未就绪、500 异常）都会落到这里。
   全部笼统提示「网络连接失败」会把用户引到错误方向——该等的是服务器，却去查自己的网。
   所以按实际情况分类，只有真的没有 HTTP 响应时才算网络问题。 */
function fcSubmitFail(panelId, err){
    var status = err && err.response ? err.response.status : undefined;
    var code = err && err.code;
    var body = err && err.response ? err.response.data : null;
    var serverMsg = (body && typeof body === 'object' && typeof body.message === 'string') ? body.message : '';
    var msg;
    if(code === 'ECONNABORTED' || code === 'ETIMEDOUT'){
        //超时：请求发出去了但一直没等到响应
        msg = '连接超时，请稍后重试';
    }else if(status === 429){
        //限流拦截器返回的是 HTTP 429，后端已给出中文文案，优先用它
        msg = serverMsg || '操作过于频繁，请稍等一会儿再试';
    }else if(status >= 500){
        //502/503/504 是网关侧拿不到上游（反向代理时后端未就绪或已停止）；
        //500 则是后端自己抛了异常，两者的说法要区分开
        var gateway = (status === 502 || status === 503 || status === 504);
        msg = serverMsg || (gateway
                ? ('服务暂时不可用（' + status + '），请稍后重试')
                : ('服务器处理出错了（' + status + '），请稍后重试'));
    }else if(status === undefined){
        //完全没拿到响应：断网、域名解析失败、连接被拒、CORS 被浏览器拦下
        msg = '无法连接服务器，请检查网络后重试';
    }else if(serverMsg){
        msg = serverMsg;
    }else{
        msg = '请求被拒绝（HTTP ' + status + '），请稍后重试';
    }
    panelTip(panelId, msg, true);
}

    let loginPage = document.getElementById('login');
    let registerPage = document.getElementById('register');

    registerPage.style.display = 'none';


    function toRegister(){
        loginPage.style.display = 'none';
        registerPage.style.display = 'block';
        //切面板时清掉另一个面板残留的红字，避免「注册成功」和上一次「账号或密码错误」同时出现
        clearFieldError('loginId');
        clearFieldError('loginPassword');
        panelTip('loginPanel', '');
    }
    function toLoginPage(){
        loginPage.style.display = 'block';
        registerPage.style.display = 'none';
        clearFieldError('registerId');
        clearFieldError('registerName');
        clearFieldError('registerPassword');
        panelTip('registerPanel', '');
    }
    //密码可见性切换：点击小眼睛在明文与密文之间切换
    function togglePassword(inputId, btn){
        let input = document.getElementById(inputId);
        let icon = btn.querySelector('i');
        if(input.type === 'password'){
            input.type = 'text';
            icon.className = 'eye slash icon';
            btn.setAttribute('title', '隐藏密码');
        }else{
            input.type = 'password';
            icon.className = 'eye icon';
            btn.setAttribute('title', '显示密码');
        }
    }
    //输入框就地提示（替代弹窗）：红框抖动 + 输入框下方文案
    function fieldError(inputId, message){
        var input = document.getElementById(inputId);
        if(input){
            var wrap = input.closest('.ui.input') || input.parentElement;
            if(wrap){
                wrap.classList.remove('field-error');
                void wrap.offsetWidth;
                wrap.classList.add('field-error');
            }
        }
        var tip = document.getElementById('tip-' + inputId);
        if(tip){
            if(message){ tip.textContent = message; tip.style.display = 'block'; }
            else{ tip.textContent = ''; tip.style.display = 'none'; }
        }
    }
    function clearFieldError(inputId){
        var input = document.getElementById(inputId);
        if(input){
            var wrap = input.closest('.ui.input') || input.parentElement;
            if(wrap){ wrap.classList.remove('field-error'); }
        }
        var tip = document.getElementById('tip-' + inputId);
        if(tip){ tip.textContent = ''; tip.style.display = 'none'; }
    }
    //面板级提示（如注册成功后），仅文字提示，不弹窗
    function panelTip(panelId, message, isError){
        var tip = document.getElementById('tip-' + panelId);
        if(!tip){ return; }
        if(message){
            tip.textContent = message;
            tip.style.color = isError ? '#e74c3c' : '#2e8b40';
            tip.style.display = 'block';
        }else{
            tip.textContent = '';
            tip.style.display = 'none';
        }
    }

    //管理员专用名称：账号与昵称都不允许使用（不区分大小写），与后端校验保持一致
    var RESERVED_ADMIN_NAMES = ['管理员', 'admin'];
    function isReservedAdminName(value){
        if(!value){ return false; }
        var lower = String(value).trim().toLowerCase();
        for(var i = 0; i < RESERVED_ADMIN_NAMES.length; i++){
            if(RESERVED_ADMIN_NAMES[i].toLowerCase() === lower){ return true; }
        }
        return false;
    }

    var registerSubmitting = false;
    function register(){
        //防止连点「提交」重复发起注册请求
        if(registerSubmitting){ return; }
        let registerId = document.querySelector('#registerId').value.trim();
        let registerName = document.querySelector('#registerName').value.trim();
        let registerPassword = document.querySelector('#registerPassword').value;
        clearFieldError('registerId');
        clearFieldError('registerName');
        clearFieldError('registerPassword');
        panelTip('registerPanel', '');
        //参数不符合规范时：直接提示规范范围（红框抖动）
        if(registerId === ''){ fieldError('registerId', '请输入账号（3–20 位）'); return; }
        if(registerId.indexOf(' ') !== -1){ fieldError('registerId', '账号不能包含空格'); return; }
        if(isReservedAdminName(registerId)){ fieldError('registerId', '该账号为管理员账号，禁止使用！'); return; }
        //长度上限与服务端保持一致（Controller.MAX_LOGIN_LENGTH / MAX_NAME_LENGTH），
        //否则前端放过的超长内容会被后端直接拒绝，用户填完才知道不行
        if(registerId.length < 3 || registerId.length > 12){ fieldError('registerId', '账号长度需为 3–12 位'); return; }
        if(registerName === ''){ fieldError('registerName', '请输入昵称（1–10 位）'); return; }
        if(registerName.indexOf(' ') !== -1){ fieldError('registerName', '昵称不能包含空格'); return; }
        if(isReservedAdminName(registerName)){ fieldError('registerName', '该昵称为管理员昵称，禁止使用！'); return; }
        if(registerName.length > 10){ fieldError('registerName', '昵称长度需为 1–10 位'); return; }
        if(registerPassword === ''){ fieldError('registerPassword', '请输入密码（6–50 位）'); return; }
        if(registerPassword.indexOf(' ') !== -1){ fieldError('registerPassword', '密码不能包含空格'); return; }
        if(registerPassword.length < 6 || registerPassword.length > 50){ fieldError('registerPassword', '密码长度需为 6–50 位'); return; }
        registerSubmitting = true;
        fcSetSubmitting('registerBtn', 'wait-register', true, '注册中…');
        axios.post(url+'/registerPost',{
            id:registerId,
            name:registerName,
            password: registerPassword
        }, {timeout:FC_SUBMIT_TIMEOUT}).then(function (response) {
            registerSubmitting = false;
            fcSetSubmitting('registerBtn', 'wait-register', false);
            if(response.data.code===200){
                //注册成功：只提示、不弹窗；自动切回登录面板并预填账号密码
                document.querySelector('#loginId').value = registerId;
                document.querySelector('#loginPassword').value = registerPassword;
                document.querySelector('#registerId').value = '';
                document.querySelector('#registerName').value = '';
                document.querySelector('#registerPassword').value = '';
                toLoginPage();
                //清掉上一次登录失败留下的红字，否则「注册成功」和「账号或密码错误」会同时显示
                clearFieldError('loginId');
                clearFieldError('loginPassword');
                panelTip('loginPanel', '注册成功，请点击「登录」进入游戏');
            }else{
                var msg = response.data.message || '注册失败';
                //管理员专用名称：服务端返回的是精确文案，直接原样显示在对应输入框下方，
                //不能被下面的「已被使用」映射改写成「已经被其他人使用」
                if(msg.indexOf('管理员') !== -1){
                    if(msg.indexOf('昵称') !== -1){ fieldError('registerName', msg); }
                    else{ fieldError('registerId', msg); }
                    return;
                }
                var taken = (msg.indexOf('已') !== -1 || msg.indexOf('使用') !== -1);
                if(msg.indexOf('昵称') !== -1 && taken){
                    fieldError('registerName', '昵称 ' + registerName + ' 已经被其他人使用了哦，换个试试');
                }else if((msg.indexOf('账号') !== -1 || msg.indexOf('账户') !== -1) && taken){
                    fieldError('registerId', '账号 ' + registerId + ' 已经被其他人使用了哦，换个试试');
                }else if(msg.indexOf('昵称') !== -1){
                    fieldError('registerName', msg);
                }else if(msg.indexOf('账号') !== -1 || msg.indexOf('账户') !== -1){
                    fieldError('registerId', msg);
                }else{
                    fieldError('registerPassword', msg);
                }
            }
        }).catch(function (e) {
            registerSubmitting = false;
            fcSetSubmitting('registerBtn', 'wait-register', false);
            console.log(e);
            fcSubmitFail('registerPanel', e);
        })
    }
    var loginSubmitting = false;
    function login(){
        //防连点：两次登录会让服务端签发的两个令牌互相顶掉，
        //先返回的那次若后写入 localStorage，进首页就会立刻被判"已在别处登录"
        if(loginSubmitting){ return; }
        let loginId = document.querySelector('#loginId').value.trim();
        let password = document.querySelector('#loginPassword').value;
        clearFieldError('loginId');
        clearFieldError('loginPassword');
        panelTip('loginPanel', '');
        if(loginId === '' || password === ''){
            if(loginId === ''){ fieldError('loginId', '请输入账号'); }
            if(password === ''){ fieldError('loginPassword', '请输入密码'); }
            return;
        }
        loginSubmitting = true;
        //「记住密码」的勾选态在点击登录的这一刻定格。按钮进入等待态后复选框仍然可点，
        //如果等响应回来再读，请求在途时的一次误触就会把最终保存的结果改成相反的值，
        //用户下次回到登录页看到的状态也就会和他点登录时看到的不一致
        var rememberWanted = !!(rememberInput && rememberInput.checked);
        fcSetSubmitting('loginBtn', 'wait-login', true, '登录中…');
        axios.post(url+'/loginPost',{
            login:loginId,
            password:password
        }, {timeout:FC_SUBMIT_TIMEOUT}).then(function (response) {
            if(response.data.code===200){
                //登录成功不弹提示，直接进入对局页
                localStorage.setItem('user',JSON.stringify(response.data.content));
                //记住用户名；勾选「记住密码」时才一并保存密码
                fcRememberUser(loginId, (response.data.content && response.data.content.name) || '', password, rememberWanted);
                //另存一份「最近一次登录成功时的勾选态」，供账号记录缺少该字段（旧数据）时兜底
                fcStoreRememberChoice(rememberWanted);
                //标记本次是刚刚登录，进入对局页时才提示「欢迎登录」（刷新不会提示）
                try{ sessionStorage.setItem('fcJustLoggedIn','1'); }catch(e){}
                window.location.href='index.html';
                //跳转期间保持「登录中…」：先恢复按钮会闪一下再消失，也等于又把按钮交还给用户
                return;
            }
            loginSubmitting = false;
            fcSetSubmitting('loginBtn', 'wait-login', false);
            //在线人数已满（业务码 503）：不是账号密码问题，用弹窗说清楚，别落到输入框下的红字里
            //服务端在签发令牌之前就拦下了，所以此时还没有进入对局页，用户停在登录页等一会儿再试即可
            if(response.data.code===503){
                var fullMsg = response.data.message || '服务器在线人数已满，请稍后再试！';
                if(window.jQuery && jQuery.alert){
                    jQuery.alert({title:'服务器在线人数已满', content:fullMsg, confirmButton:'知道了'});
                }else{
                    panelTip('loginPanel', fullMsg, true);
                }
                return;
            }
            var msg = response.data.message || '登录失败';
            if(msg.indexOf('密码') !== -1){ fieldError('loginPassword', msg); }
            else if(msg.indexOf('账号') !== -1 || msg.indexOf('账户') !== -1){ fieldError('loginId', msg); }
            else { fieldError('loginId', msg); }
        }).catch(function (e) {
            loginSubmitting = false;
            fcSetSubmitting('loginBtn', 'wait-login', false);
            console.log(e);
            fcSubmitFail('loginPanel', e);
        })
    }

    //输入时自动清除该输入框的错误提示
    ['loginId','loginPassword','registerId','registerName','registerPassword'].forEach(function(fieldId){
        var el = document.getElementById(fieldId);
        if(el){ el.addEventListener('input', function(){ clearFieldError(fieldId); }); }
    });

    //会话失效提示：对局页（或页面打开时的登录态探测）会写入 sessionStorage，
    //这里在页面加载后立即弹出唯一一个说明原因的提示，不需要用户先点任何东西
    (function(){
        try{
            var raw = sessionStorage.getItem('fcLoginNotice');
            if(!raw){ return; }
            sessionStorage.removeItem('fcLoginNotice');
            var info = JSON.parse(raw) || {};
            var title = info.title || '登录提示';
            var content = info.content || '请重新登录后继续操作。';
            var okText = info.ok || '知道了';
            if(window.jQuery && jQuery.alert){
                jQuery.alert({title:title, content:content, confirmButton:okText});
            }else{
                window.alert(title + '\n' + content);
            }
        }catch(e){}
    })();

    /* ===== 已登录账号记忆 + 记住密码 =====
       账号默认自动记住（下次打开登录页自动填上次用的账号，点右侧箭头可查看/切换/删除）；
       密码只在该账号勾选「记住密码」并登录成功后才保存，切换未勾选的账号不会自动填密码。
       密码在本地做一层混淆后存放，仅避免明文裸露，不能替代系统账号安全。 */
    var FC_USERS_KEY = 'fcLoginUsers';
    var FC_USERS_MAX = 8;
    var FC_MASK_KEY = 'fc-five-chess-2024';
    var FC_AVATAR_COLORS = ['#2185d0', '#21ba45', '#f2711c', '#a333c8', '#00a3a3', '#e061a1'];

    var accountMenu = document.getElementById('accountMenu');
    var accountToggle = document.getElementById('accountToggle');
    var rememberInput = document.getElementById('rememberPassword');
    var loginIdInput = document.getElementById('loginId');
    var loginPasswordInput = document.getElementById('loginPassword');
    var accountWrap = accountMenu && accountMenu.parentElement;
    var accountMenuOpen = false;

    //本地混淆：encodeURIComponent 后逐字符与固定串异或，再 base64；解码为其逆过程
    function fcMask(text){
        try{
            var s = encodeURIComponent(String(text));
            var out = '';
            for(var i = 0; i < s.length; i++){
                out += String.fromCharCode(s.charCodeAt(i) ^ FC_MASK_KEY.charCodeAt(i % FC_MASK_KEY.length));
            }
            return 'v1:' + btoa(out);
        }catch(e){
            return '';
        }
    }
    function fcUnmask(value){
        try{
            if(!value || value.indexOf('v1:') !== 0){ return ''; }
            var raw = atob(value.slice(3));
            var s = '';
            for(var i = 0; i < raw.length; i++){
                s += String.fromCharCode(raw.charCodeAt(i) ^ FC_MASK_KEY.charCodeAt(i % FC_MASK_KEY.length));
            }
            return decodeURIComponent(s);
        }catch(e){
            return '';
        }
    }
    function fcLoadUsers(){
        try{
            var list = JSON.parse(localStorage.getItem(FC_USERS_KEY) || '[]');
            if(!Array.isArray(list)){ return []; }
            return list.filter(function(u){ return u && typeof u.login === 'string' && u.login !== ''; });
        }catch(e){
            return [];
        }
    }
    function fcStoreUsers(list){
        try{
            localStorage.setItem(FC_USERS_KEY, JSON.stringify(list.slice(0, FC_USERS_MAX)));
        }catch(e){}
    }
    function fcFindUser(login){
        var key = String(login || '').trim();
        if(key === ''){ return null; }
        var list = fcLoadUsers();
        for(var i = 0; i < list.length; i++){
            if(list[i].login === key){ return list[i]; }
        }
        return null;
    }
    //登录成功后记录/更新该账号：默认记住用户名，勾选记住密码才保存密码（取消勾选会清掉已存的密码）
    function fcRememberUser(login, name, password, remember){
        var key = String(login || '').trim();
        if(key === ''){ return; }
        var list = fcLoadUsers();
        var item = null;
        var rest = [];
        for(var i = 0; i < list.length; i++){
            if(list[i].login === key){ item = list[i]; } else { rest.push(list[i]); }
        }
        if(!item){ item = { login: key }; }
        item.name = name || item.name || '';
        item.time = Date.now();
        item.remember = !!remember;
        if(remember && password){ item.password = fcMask(password); }
        else { delete item.password; }
        rest.unshift(item);
        fcStoreUsers(rest);
    }
    //移除某个账号（含已保存的密码）
    function fcRemoveUser(login){
        var key = String(login || '').trim();
        var list = fcLoadUsers().filter(function(u){ return u.login !== key; });
        fcStoreUsers(list);
    }
    function fcEscapeHtml(text){
        return String(text == null ? '' : text)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }
    function fcAvatarText(login){
        var text = String(login || '').trim();
        return text ? text.charAt(0).toUpperCase() : '?';
    }
    function fcAvatarColor(login){
        var text = String(login || '');
        var sum = 0;
        for(var i = 0; i < text.length; i++){ sum += text.charCodeAt(i); }
        return FC_AVATAR_COLORS[sum % FC_AVATAR_COLORS.length];
    }
    function fcAgoText(ts){
        var diff = Date.now() - (ts || 0);
        if(!ts || diff < 0){ return ''; }
        if(diff < 60 * 1000){ return '刚刚'; }
        if(diff < 60 * 60 * 1000){ return Math.floor(diff / 60000) + ' 分钟前'; }
        if(diff < 24 * 60 * 60 * 1000){ return Math.floor(diff / 3600000) + ' 小时前'; }
        if(diff < 7 * 24 * 60 * 60 * 1000){ return Math.floor(diff / 86400000) + ' 天前'; }
        var d = new Date(ts);
        return (d.getMonth() + 1) + '月' + d.getDate() + '日';
    }
    function fcCurrentLogin(){
        return loginIdInput ? String(loginIdInput.value || '').trim() : '';
    }
    function fcClosest(node, className){
        while(node && node !== document){
            if(node.classList && node.classList.contains(className)){ return node; }
            node = node.parentElement;
        }
        return null;
    }
    //渲染账号下拉列表：昵称/最近使用时间做副标题，当前账号打勾，右侧 × 删除
    function fcRenderUsers(){
        if(!accountMenu){ return; }
        var list = fcLoadUsers();
        if(!list.length){
            accountMenu.innerHTML = '<div class="fc-user-empty">还没有登录过的账号</div>';
            return;
        }
        var active = fcCurrentLogin();
        var html = '';
        for(var i = 0; i < list.length; i++){
            var u = list[i];
            var isActive = (u.login === active);
            var sub = fcEscapeHtml(u.name || '');
            var ago = fcAgoText(u.time);
            if(ago){ sub = sub ? (sub + ' · ' + ago) : ago; }
            html += '<div class="fc-user-item' + (isActive ? ' active' : '') + '" data-login="' + fcEscapeHtml(u.login)
                + '" role="option" aria-selected="' + (isActive ? 'true' : 'false') + '">'
                + '<span class="fc-user-avatar" style="background:' + fcAvatarColor(u.login) + '">' + fcEscapeHtml(fcAvatarText(u.login)) + '</span>'
                + '<span class="fc-user-meta"><span class="fc-user-name">' + fcEscapeHtml(u.login) + '</span>'
                + '<span class="fc-user-sub">' + sub + '</span></span>'
                + '<span class="fc-user-check">✓</span>'
                + '<span class="fc-user-del" data-del="1" title="移除该账号">×</span>'
                + '</div>';
        }
        accountMenu.innerHTML = html;
    }
    function fcOpenMenu(){
        if(!accountMenu || !accountToggle || accountMenuOpen){ return; }
        if(!fcLoadUsers().length){ return; }
        fcRenderUsers();
        accountMenu.classList.add('open');
        accountToggle.classList.add('open');
        accountToggle.setAttribute('aria-expanded', 'true');
        accountMenuOpen = true;
    }
    function fcCloseMenu(){
        if(!accountMenu || !accountMenuOpen){ return; }
        accountMenu.classList.remove('open');
        accountToggle.classList.remove('open');
        accountToggle.setAttribute('aria-expanded', 'false');
        accountMenuOpen = false;
    }
    //选中某个账号：填账号；只有该账号勾选过记住密码才自动填密码，否则清空密码框
    function fcApplyUser(user){
        if(!user || !loginIdInput){ return; }
        loginIdInput.value = user.login;
        var remembered = !!(user.remember && user.password);
        if(loginPasswordInput){
            loginPasswordInput.value = remembered ? fcUnmask(user.password) : '';
        }
        if(rememberInput){ rememberInput.checked = !!user.remember; }
        clearFieldError('loginId');
        clearFieldError('loginPassword');
        panelTip('loginPanel', '');
        fcCloseMenu();
    }

    if(accountToggle){
        accountToggle.addEventListener('click', function(e){
            e.preventDefault();
            e.stopPropagation();
            if(accountMenuOpen){ fcCloseMenu(); } else { fcOpenMenu(); }
        });
    }
    if(loginIdInput){
        //点账号框也能展开（和点箭头同效），但不在 focus 时自动弹，避免用键盘编辑时被打断
        loginIdInput.addEventListener('click', function(){ fcOpenMenu(); });
        //一旦开始手动输入就收起列表，不挡住输入内容
        loginIdInput.addEventListener('input', function(){ fcCloseMenu(); });
    }
    if(accountMenu){
        accountMenu.addEventListener('click', function(e){
            e.stopPropagation();
            var delBtn = fcClosest(e.target, 'fc-user-del');
            var itemEl = fcClosest(e.target, 'fc-user-item');
            if(!itemEl){ return; }
            var login = itemEl.getAttribute('data-login') || '';
            if(delBtn){
                fcRemoveUser(login);
                //删掉的正是当前正在填的账号：清空密码与勾选，避免留下已不可用的密码
                if(login === fcCurrentLogin()){
                    if(loginPasswordInput){ loginPasswordInput.value = ''; }
                    if(rememberInput){ rememberInput.checked = false; }
                }
                fcRenderUsers();
                return;
            }
            fcApplyUser(fcFindUser(login));
        });
    }
    document.addEventListener('click', function(e){
        if(!accountMenuOpen){ return; }
        if(accountWrap && accountWrap.contains(e.target)){ return; }
        fcCloseMenu();
    });
    document.addEventListener('keydown', function(e){
        if(e.key === 'Escape' || e.keyCode === 27){ fcCloseMenu(); }
    });

    /* ===== 「记住密码」的勾选态 =====
       规则：登录页上看到的勾选态 = 上一次登录成功那一刻的勾选态。
       它以账号记录里的 remember 为准；旧版本写下的记录没有这个字段，
       这时用全局的 fcRememberLast 兜底，避免升级后老用户发现勾选被重置。 */
    var FC_REMEMBER_KEY = 'fcRememberLast';
    function fcStoreRememberChoice(remember){
        try{ localStorage.setItem(FC_REMEMBER_KEY, remember ? '1' : '0'); }catch(e){}
    }
    function fcLoadRememberChoice(){
        try{
            var value = localStorage.getItem(FC_REMEMBER_KEY);
            if(value === '1'){ return true; }
            if(value === '0'){ return false; }
        }catch(e){}
        return null;
    }
    function fcRememberStateOf(user){
        if(user && typeof user.remember === 'boolean'){ return user.remember; }
        var choice = fcLoadRememberChoice();
        return choice === null ? false : choice;
    }
    //账号记录里记住的密码明文；没勾选记住密码或记录里没有密码时为空串
    function fcRememberedPassword(user){
        if(!user || !user.remember || !user.password){ return ''; }
        return fcUnmask(user.password);
    }
    //把「账号 / 密码 / 记住密码」摆成上次登录成功时的样子。
    //三者都来自同一条账号记录，避免出现「勾着记住密码、密码框却是空的」这种自相矛盾的画面。
    //force=true 时无视输入框里的现值强制覆盖：从往返缓存恢复的页面带着浏览器还原的字段值，
    //那份值可能已被浏览器的密码管理器清掉，只有本地记录才是准的。
    function fcRestoreLastUser(force){
        var list = fcLoadUsers();
        if(!list.length){ return; }
        var last = list[0];
        if(loginIdInput && (force || !loginIdInput.value)){ loginIdInput.value = last.login; }
        if(rememberInput){ rememberInput.checked = fcRememberStateOf(last); }
        if(loginPasswordInput && (force || !loginPasswordInput.value)){
            loginPasswordInput.value = fcRememberedPassword(last);
        }
    }
    fcRestoreLastUser(false);

    /* ===== 密码框的「守卫回填」 =====
       只在框确实为空时补回记住的密码。
       移动端浏览器（尤其 Chrome 的密码管理器）会把「离开页面时记下的表单状态」在 pageshow 之后
       再还原/清空一次——我们早在 pageshow 里就把密码填好了，随后却被这一步抹掉，
       于是看到的就是「勾选态还在、密码没了」。这里在页面显示后分几个时间点补查，
       一旦用户自己动了键盘/粘贴就立刻退场，绝不覆盖用户输入。 */
    var fcPwdGuardTimers = [];
    function fcStopPwdGuard(){
        for(var i = 0; i < fcPwdGuardTimers.length; i++){ clearTimeout(fcPwdGuardTimers[i]); }
        fcPwdGuardTimers = [];
    }
    function fcGuardPassword(){
        if(!loginPasswordInput){ return; }
        var list = fcLoadUsers();
        if(!list.length){ return; }
        var last = list[0];
        var want = fcRememberedPassword(last);
        if(!want || loginPasswordInput.value !== ''){ return; }
        loginPasswordInput.value = want;
        if(rememberInput){ rememberInput.checked = true; }
        if(loginIdInput && !loginIdInput.value){ loginIdInput.value = last.login; }
    }
    function fcStartPwdGuard(){
        fcStopPwdGuard();
        //时间点覆盖「立刻」「浏览器还原表单状态之后」「密码管理器稍晚才动」三档，
        //最后一档之后还没被清空，就说明字段是稳的，不必再查
        [0, 150, 500, 1200, 2500].forEach(function(ms){
            fcPwdGuardTimers.push(setTimeout(fcGuardPassword, ms));
        });
    }
    if(loginPasswordInput){
        ['keydown', 'paste', 'cut', 'input'].forEach(function(type){
            loginPasswordInput.addEventListener(type, fcStopPwdGuard);
        });
    }

    //页面刚加载、还没进过等待态时先把两颗按钮的初始文案记下来：
    //复位时若拿着「登录中…」的按钮，只有靠它才能还原成「登录 / 注册」
    ['loginBtn', 'registerBtn'].forEach(function(id){
        var btn = document.getElementById(id);
        var label = btn ? btn.querySelector('.fc-btn-text') : null;
        if(btn && label && !btn.getAttribute('data-idle-text')){
            btn.setAttribute('data-idle-text', label.textContent);
        }
    });

    /* ===== 浏览器「后退」回到本页时的状态复位 =====
       登录成功后用 location.href 跳走，登录页会进往返缓存（bfcache）。点「后退」回来时，
       浏览器把页面原样恢复——包括那颗已禁用、文案停在「登录中…」的按钮和正在转的圈。
       可那次请求的回调早就返回了（成功分支故意不恢复按钮，避免跳转前闪一下），
       不会再有任何代码把按钮交还给用户，页面就永远钉在「登录中…」直到超时/刷新。
       所以从缓存恢复时把整页复位成初始空闲态：按钮还给用户、等待提示收起、面板回登录页，
       并按「上次登录成功时的选择」重新摆正「记住密码」的勾选态。 */
    function fcResetPageToIdle(){
        loginSubmitting = false;
        registerSubmitting = false;
        fcSetSubmitting('loginBtn', 'wait-login', false);
        fcSetSubmitting('registerBtn', 'wait-register', false);
        panelTip('loginPanel', '');
        panelTip('registerPanel', '');
        toLoginPage();
        clearFieldError('loginId');
        clearFieldError('loginPassword');
        fcResetPasswordEye();
        //强制按本地记录重填：缓存里的字段值可能是浏览器给的旧值或被清空的空值
        fcRestoreLastUser(true);
        fcStartPwdGuard();
    }
    /* 「显示密码」只是前端的 type 开关，跳转前若停在明文态，回到本页应恢复成密文。
       缓存恢复会把 type=text 和斜杠眼睛图标一起带回来，不清掉就等于把密码一直亮着 */
    function fcResetPasswordEye(){
        var eye = document.querySelector('.password-input .password-eye');
        var icon = eye ? eye.querySelector('i') : null;
        if(loginPasswordInput && loginPasswordInput.type !== 'password'){ loginPasswordInput.type = 'password'; }
        if(icon){ icon.className = 'eye icon'; }
        if(eye){ eye.setAttribute('title', '显示密码'); }
    }
    window.addEventListener('pageshow', function(e){
        if(e.persisted){
            fcResetPageToIdle();
            return;
        }
        //不是从缓存恢复（整页重载/首次进入）时也补一次守卫：
        //移动端的密码管理器有可能在 DOMContentLoaded 之后才动这个密码框
        fcRestoreLastUser(false);
        fcStartPwdGuard();
    });
