// 阶段 6E.1 子目录独立脚本入口示例（验证单扩展多脚本登录方法与包内相对子路径安全解析）。
globalThis.flowtoneLoginExtension = {
  async start() {
    login.onEvent(async (event) => {
      if (event.actionId !== 'redeem_passcode') {
        await login.fail('不支持的通行码操作');
        return;
      }
      const passcode = String(event.values?.passcode || '').trim();
      if (!passcode) {
        await login.fail('请输入一次性通行码');
        return;
      }
      const response = await login.http.request({
        url: 'https://auth.script-music.example.test/v1/passcode/exchange',
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Accept': 'application/json'
        },
        body: JSON.stringify({ passcode })
      });
      let payload = {};
      try {
        payload = response.body ? JSON.parse(response.body) : {};
      } catch (_) {
        payload = {};
      }
      if (response.status !== 200 || typeof payload.access_token !== 'string') {
        await login.fail(payload.message || '一次性通行码无效');
        return;
      }
      await login.complete({
        'token.access': payload.access_token
      });
    });

    await login.ui.render({
      revision: 1,
      title: '一次性通行码登录',
      components: [
        {
          type: 'passwordField',
          id: 'passcode',
          label: '通行码',
          required: true
        },
        {
          type: 'button',
          label: '兑换凭据',
          actionId: 'redeem_passcode',
          submitFields: ['passcode']
        }
      ]
    });
  }
};
