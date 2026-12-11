// 阶段 6E.1/6E.2 一次性 Login Isolate 示例分步网络登录脚本（完全虚构的示例音乐服务，仅与受控测试夹具交互）。
(() => {
  let currentRevision = 0;
  let pendingChallengeToken = null;
  let pendingChallengeCookie = null;
  let pendingChallengePrompt = '请输入收到的 6 位安全验证码。';
  let rememberDevicePreference = true;
  let configuredRegion = 'default';

  function nextRevision() {
    currentRevision += 1;
    return currentRevision;
  }

  function extractFirstCookiePair(setCookies) {
    if (!Array.isArray(setCookies) || setCookies.length === 0) return null;
    const first = String(setCookies[0] || '');
    const semi = first.indexOf(';');
    const pair = (semi >= 0 ? first.slice(0, semi) : first).trim();
    return pair.length > 0 ? pair : null;
  }

  async function renderAccountForm(errorInfo) {
    const components = [
      {
        type: 'text',
        id: 'intro',
        variant: 'secondary',
        text: '密码仅在点击“登录”时主动提交至本次一次性登录沙盒。'
      }
    ];
    if (errorInfo && errorInfo.message) {
      const errComp = {
        type: 'error',
        id: 'account_error',
        message: String(errorInfo.message)
      };
      if (errorInfo.fieldId) {
        errComp.fieldId = String(errorInfo.fieldId);
      }
      components.push(errComp);
    }
    components.push(
      {
        type: 'textField',
        id: 'email',
        label: '邮箱',
        placeholder: 'listener@example.test',
        inputType: 'email',
        maxLength: 120,
        required: true
      },
      {
        type: 'passwordField',
        id: 'password',
        label: '密码',
        placeholder: '请输入测试密码',
        maxLength: 128,
        required: true
      },
      {
        type: 'checkbox',
        id: 'remember_device',
        label: '记住此测试设备会话（虚构选项）',
        defaultChecked: rememberDevicePreference
      },
      {
        type: 'button',
        label: '登录',
        actionId: 'submit_credentials',
        variant: 'primary',
        submitFields: ['email', 'password', 'remember_device']
      }
    );

    await login.ui.render({
      revision: nextRevision(),
      title: '示例账户登录',
      description: '输入虚构示例音乐服务的测试邮箱与密码。',
      components
    });
  }

  async function renderChallengeForm(errorMessage) {
    const components = [
      {
        type: 'text',
        id: 'challenge_hint',
        variant: 'normal',
        text: pendingChallengePrompt
      }
    ];
    if (errorMessage) {
      components.push({
        type: 'error',
        id: 'otp_error',
        fieldId: 'verification_code',
        message: String(errorMessage)
      });
    }
    components.push(
      {
        type: 'codeField',
        id: 'verification_code',
        label: '安全验证码',
        placeholder: '6 位数字验证码',
        required: true,
        length: 6,
        charset: 'digits'
      },
      {
        type: 'button',
        label: '验证并完成登录',
        actionId: 'verify_code',
        variant: 'primary',
        submitFields: ['verification_code']
      },
      {
        type: 'button',
        label: '放弃本次验证',
        actionId: 'abort_login',
        variant: 'text',
        submitFields: []
      }
    );

    await login.ui.render({
      revision: nextRevision(),
      title: '安全验证码确认',
      description: '示例服务要求输入二次验证码以完成本次登录。',
      components
    });
  }

  async function handleSubmitCredentials(event) {
    const email = String(event.values?.email || '').trim();
    const password = String(event.values?.password || '');
    if (typeof event.values?.remember_device === 'boolean') {
      rememberDevicePreference = event.values.remember_device;
    }
    if (!email || !password) {
      await login.fail('请输入示例账号邮箱与密码');
      return;
    }

    const response = await login.http.request({
      url: 'https://auth.script-music.example.test/v1/session/start',
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Accept': 'application/json',
        'X-Auth-Region': configuredRegion
      },
      body: JSON.stringify({
        email,
        password,
        rememberDevice: rememberDevicePreference
      })
    });

    let payload = {};
    try {
      payload = response.body ? JSON.parse(response.body) : {};
    } catch (_) {
      payload = {};
    }

    if (response.status !== 200) {
      if (payload.recoverable === true) {
        await renderAccountForm({
          message: payload.message || '账号或密码校验未通过，请重新输入',
          fieldId: payload.fieldId || null
        });
        return;
      }
      await login.fail(payload.message || '账号或密码校验未通过');
      return;
    }

    if (payload.status === 'challenge_required' && typeof payload.challenge_token === 'string') {
      pendingChallengeToken = payload.challenge_token;
      pendingChallengeCookie = extractFirstCookiePair(response.setCookies);
      pendingChallengePrompt = payload.prompt || '请输入收到的 6 位安全验证码。';
      await renderChallengeForm(null);
      return;
    }

    if (typeof payload.access_token === 'string' && payload.access_token.length > 0) {
      const outputs = {
        'token.access': payload.access_token
      };
      if (rememberDevicePreference &&
          typeof payload.device_session === 'string' &&
          payload.device_session.length > 0) {
        outputs['cookie.device_session'] = payload.device_session;
      }
      await login.complete(outputs);
      return;
    }

    await login.fail('示例认证响应缺少有效凭据字段');
  }

  async function handleVerifyCode(event) {
    if (!pendingChallengeToken) {
      await login.fail('验证会话不存在或已失效');
      return;
    }
    const code = String(event.values?.verification_code || '').trim();
    if (!code) {
      await login.fail('验证码不能为空');
      return;
    }

    const headers = {
      'Content-Type': 'application/json',
      'Accept': 'application/json',
      'Authorization': 'Bearer ' + pendingChallengeToken,
      'X-Auth-Region': configuredRegion
    };
    if (pendingChallengeCookie) {
      headers['Cookie'] = pendingChallengeCookie;
    }

    const response = await login.http.request({
      url: 'https://auth.script-music.example.test/v1/session/verify',
      method: 'POST',
      headers,
      body: JSON.stringify({
        verification_code: code
      })
    });

    let payload = {};
    try {
      payload = response.body ? JSON.parse(response.body) : {};
    } catch (_) {
      payload = {};
    }

    if (response.status !== 200 || typeof payload.access_token !== 'string') {
      if (payload.recoverable === true) {
        await renderChallengeForm(payload.message || '安全验证码不正确，请重新输入');
        return;
      }
      await login.fail(payload.message || '安全验证码校验失败');
      return;
    }

    pendingChallengeToken = null;
    pendingChallengeCookie = null;

    const outputs = {
      'token.access': payload.access_token
    };
    if (rememberDevicePreference &&
        typeof payload.device_session === 'string' &&
        payload.device_session.length > 0) {
      outputs['cookie.device_session'] = payload.device_session;
    }
    await login.complete(outputs);
  }

  globalThis.flowtoneLoginExtension = {
    async start() {
      const regionValue = login.config.get('auth_region');
      if (typeof regionValue === 'string' && regionValue.length > 0) {
        configuredRegion = regionValue;
      }

      login.onEvent(async (event) => {
        if (event.actionId === 'submit_credentials') {
          await handleSubmitCredentials(event);
        } else if (event.actionId === 'verify_code') {
          await handleVerifyCode(event);
        } else if (event.actionId === 'abort_login') {
          pendingChallengeToken = null;
          pendingChallengeCookie = null;
          await login.fail('已在验证码步骤取消本次登录');
        } else {
          await login.fail('未知的登录动作');
        }
      });

      await renderAccountForm(null);
    }
  };
})();
