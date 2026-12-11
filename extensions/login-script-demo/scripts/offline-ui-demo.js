// 阶段 6E.2 完全离线声明式 UI 交互演示脚本（仅用于真机与自动化测试验收，全程不发起外部请求，仅接受明确标记的虚构测试数据）。
(() => {
  const DEMO_EMAIL = 'demo@example.test';
  const DEMO_PASSWORD = 'demo-pass-1234';
  const DEMO_OTP = '123456';

  let revision = 0;
  let selectedChannel = 'email_otp';
  let issueDeviceSession = true;
  let accountStepPassed = false;

  function nextRev() {
    revision += 1;
    return revision;
  }

  async function renderStepOne(formError, passwordFieldError) {
    accountStepPassed = false;
    const components = [
      {
        type: 'text',
        id: 'demo_heading',
        variant: 'heading',
        text: '虚构测试凭据说明（请勿输入任何真实账号或密码）'
      },
      {
        type: 'text',
        id: 'demo_credentials_hint',
        variant: 'secondary',
        text: '演示邮箱：demo@example.test\n演示密码：demo-pass-1234\n演示验证码：123456（输入其他值可模拟服务端校验错误并测试重新提交）'
      }
    ];

    if (formError) {
      components.push({
        type: 'error',
        id: 'step1_form_error',
        message: formError
      });
    }
    if (passwordFieldError) {
      components.push({
        type: 'error',
        id: 'step1_pw_error',
        fieldId: 'password',
        message: passwordFieldError
      });
    }

    components.push(
      {
        type: 'textField',
        id: 'email',
        label: '虚构演示邮箱',
        placeholder: DEMO_EMAIL,
        inputType: 'email',
        maxLength: 64,
        required: true
      },
      {
        type: 'passwordField',
        id: 'password',
        label: '虚构演示密码',
        placeholder: DEMO_PASSWORD,
        maxLength: 64,
        required: true
      },
      {
        type: 'select',
        id: 'verify_channel',
        label: '模拟二次验证通道',
        required: true,
        defaultOptionId: selectedChannel,
        options: [
          { id: 'email_otp', label: '模拟邮箱 6 位验证码' },
          { id: 'sms_otp', label: '模拟短信 6 位验证码' }
        ]
      },
      {
        type: 'checkbox',
        id: 'issue_device_cookie',
        label: '同时生成可选设备会话 Cookie（虚构）',
        defaultChecked: issueDeviceSession
      },
      {
        type: 'button',
        label: '下一步：模拟服务端账密校验',
        actionId: 'submit_demo_account',
        variant: 'primary',
        submitFields: ['email', 'password', 'verify_channel', 'issue_device_cookie']
      },
      {
        type: 'button',
        label: '主动放弃演示登录',
        actionId: 'abort_demo',
        variant: 'text',
        submitFields: []
      }
    );

    await login.ui.render({
      revision: nextRev(),
      title: '离线声明式登录演示',
      description: '本流程不连接任何外部网络，仅在一次性沙盒内演示完整多轮交互协议。',
      components
    });
  }

  async function renderStepTwo(otpFieldError) {
    const channelText = selectedChannel === 'sms_otp' ? '模拟短信通道' : '模拟邮箱通道';
    const components = [
      {
        type: 'text',
        id: 'step2_channel_info',
        variant: 'normal',
        text: '已选择「' + channelText + '」。请输入虚构 6 位验证码 123456（输入 000000 等其他 6 位数字可测试错误提示与重提）。'
      }
    ];

    if (otpFieldError) {
      components.push({
        type: 'error',
        id: 'step2_otp_error',
        fieldId: 'otp_code',
        message: otpFieldError
      });
    }

    components.push(
      {
        type: 'codeField',
        id: 'otp_code',
        label: '虚构安全验证码',
        placeholder: DEMO_OTP,
        required: true,
        length: 6,
        charset: 'digits'
      },
      {
        type: 'button',
        label: '确认验证码并交接测试凭据',
        actionId: 'verify_demo_otp',
        variant: 'primary',
        submitFields: ['otp_code']
      },
      {
        type: 'button',
        label: '返回修改演示账密',
        actionId: 'back_to_step1',
        variant: 'secondary',
        submitFields: []
      },
      {
        type: 'button',
        label: '主动取消演示',
        actionId: 'abort_demo',
        variant: 'text',
        submitFields: []
      }
    );

    await login.ui.render({
      revision: nextRev(),
      title: '模拟二次验证码校验',
      description: '验证新 revision 文档切换、敏感输入清空与验证码约束。',
      components
    });
  }

  globalThis.flowtoneLoginExtension = {
    async start() {
      login.onEvent(async (event) => {
        if (event.actionId === 'abort_demo') {
          await login.fail('已在演示表单中主动取消本次登录');
          return;
        }
        if (event.actionId === 'back_to_step1') {
          await renderStepOne(null, null);
          return;
        }
        if (event.actionId === 'submit_demo_account') {
          const email = String(event.values?.email || '').trim().toLowerCase();
          const password = String(event.values?.password || '');
          const channel = String(event.values?.verify_channel || 'email_otp');
          if (channel === 'email_otp' || channel === 'sms_otp') {
            selectedChannel = channel;
          }
          if (typeof event.values?.issue_device_cookie === 'boolean') {
            issueDeviceSession = event.values.issue_device_cookie;
          }
          if (email !== DEMO_EMAIL || password !== DEMO_PASSWORD) {
            await renderStepOne(
              '模拟服务端拒绝：账号或密码与虚构演示凭据不一致，请使用 demo@example.test 与 demo-pass-1234 重新提交。',
              password !== DEMO_PASSWORD ? '演示密码不匹配（预期：demo-pass-1234）' : null
            );
            return;
          }
          accountStepPassed = true;
          await renderStepTwo(null);
          return;
        }
        if (event.actionId === 'verify_demo_otp') {
          if (!accountStepPassed) {
            await renderStepOne('演示会话状态已重置，请重新提交演示账密。', null);
            return;
          }
          const otp = String(event.values?.otp_code || '').trim();
          if (otp !== DEMO_OTP) {
            await renderStepTwo('模拟服务端验证码校验未通过：请输入虚构验证码 123456 重新提交。');
            return;
          }
          const outputs = {
            'token.access': 'demo_offline_script_token_v0160'
          };
          if (issueDeviceSession) {
            outputs['cookie.device_session'] = 'demo_offline_device_session_v1';
          }
          await login.complete(outputs);
          return;
        }
        await login.fail('未知的演示操作');
      });

      await renderStepOne(null, null);
    }
  };
})();
