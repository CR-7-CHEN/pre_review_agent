async (page) => {
  const check = (condition, message) => {
    if (!condition) throw new Error(message);
  };
  let reads = 0,
    nextRuleId = 7,
    conflict = false;
  let server = [
    { id: 'R1', content: '# R1 原规则\n\n判定标准。' },
    { id: 'R2', content: '# 凭据规则' },
  ];
  const writes = [];
  await page.unroute('**/api/**');
  await page.route('**/api/**', async (route) => {
    const req = route.request(),
      path = req.url().split('/api/').pop().split('?')[0];
    const json = (body, status = 200) =>
      route.fulfill({
        status,
        contentType: 'application/json',
        body: JSON.stringify(body),
      });
    if (path === 'auth/session') return json({ username: 'fixture' });
    if (path === 'auth/csrf')
      return json({ token: 'fixture', headerName: 'X-CSRF-TOKEN' });
    if (path === 'admin/model')
      return json({
        baseUrl: '',
        modelId: '',
        apiKeySuffix: '',
        configured: false,
      });
    if (path === 'admin/notification')
      return json({
        method: 'NONE',
        recipient: '',
        smtp: {
          host: '',
          port: 587,
          from: '',
          username: '',
          security: 'STARTTLS',
          passwordConfigured: false,
          configured: false,
        },
      });
    if (path === 'admin/github') return json({tokenConfigured:false,tokenSuffix:'',secretConfigured:false});
    if (path === 'admin/gitlab') return json({url:'https://gitlab.com',tokenConfigured:false,tokenSuffix:'',secretConfigured:false});
    if (path.endsWith('/repositories')) return json({items: [], truncated: false});
    if (path === 'admin/reviews')
      return json({ items: [], total: 0, page: 1, size: 10 });
    if (path === 'admin/rules' && req.method() === 'GET') {
      reads++;
      return json(server);
    }
    if (path.startsWith('admin/rules')) {
      check(
        (await req.allHeaders())['x-csrf-token'] === 'fixture',
        '缺少 CSRF',
      );
      const body = req.postDataJSON();
      writes.push({ method: req.method(), path, body });
      if (conflict) return json({ message: '内容已改变' }, 409);
      if (req.method() === 'POST') {
        const added = { id: 'R' + nextRuleId++, content: body.content };
        server.push(added);
        return json(added);
      }
      const id = path.split('/').pop(),
        current = server.find((rule) => rule.id === id);
      check(body.previousContent === current.content, '未传入完整原内容');
      if (req.method() === 'PUT') {
        current.content = body.content;
        return json(current);
      }
      if (req.method() === 'DELETE') {
        server = server.filter((rule) => rule.id !== id);
        return json({ ok: true });
      }
    }
    throw new Error(path);
  });
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.goto('http://127.0.0.1:5797');
  const panel = page.getByRole('region', { name: '评审规范', exact: true });
  const dialog = page.getByRole('dialog', { name: /^编辑规则 R\d+$/ });
  const editor = dialog.getByRole('textbox');
  const closeEdit = async () => {
    await dialog.getByRole('button', { name: '关闭编辑' }).click();
    await dialog.waitFor({ state: 'hidden' });
  };
  const edit = async (id) => {
    await panel.getByRole('button', { name: '编辑 ' + id, exact: true }).click();
    await dialog.waitFor({ state: 'visible' });
  };
  const remove = (id) => panel.getByRole('button', { name: '删除 ' + id, exact: true }).click();
  await panel.getByRole('button', { name: '管理规则' }).waitFor();
  check(reads === 0, '折叠时提前读取规则');
  await panel.getByRole('button', { name: '管理规则' }).click();
  await panel.getByRole('button', { name: '新增规则' }).waitFor();
  check((await panel.getByRole('combobox').count()) === 0, '仍显示规则下拉框');
  check((await page.getByLabel('R1 · Markdown 内容').count()) === 0, '未点击编辑时不应显示编辑器');
  await edit('R1');
  check(
    (await editor.getAttribute('maxlength')) === '16000',
    '规则字符限制未生效',
  );
  check(reads === 1, '展开未读取');
  await editor.fill('# 草稿 R1');
  check(
    (await panel.getByText('R1 · 原规则', { exact: true }).count()) === 1,
    '列表标题编号重复或随未保存草稿变化',
  );
  await closeEdit();
  check(writes.length === 0, '关闭编辑触发了保存');
  await edit('R2');
  await editor.fill('# 草稿 R2');
  await closeEdit();
  await edit('R1');
  check((await editor.inputValue()) === '# 草稿 R1', '切换丢失草稿');
  await closeEdit();
  await panel.getByRole('button', { name: '收起规则' }).click();
  await panel.getByRole('button', { name: '管理规则' }).click();
  await edit('R1');
  check(
    reads === 1 && (await editor.inputValue()) === '# 草稿 R1',
    '折叠丢失草稿或重复读取',
  );
  await editor.fill(' \n ');
  check(
    await dialog.getByRole('button', { name: '保存规则' }).isDisabled(),
    '允许空内容',
  );
  await editor.fill('# 草稿 R1');
  conflict = true;
  await dialog.getByRole('button', { name: '保存规则' }).click();
  await dialog.getByText(/草稿已保留/).waitFor();
  check((await editor.inputValue()) === '# 草稿 R1', '冲突清空了草稿');
  await dialog.getByRole('button', { name: '重新读取' }).click();
  await page.getByRole('button', { name: '保留草稿', exact: true }).click();
  check((await editor.inputValue()) === '# 草稿 R1', '取消读取仍丢弃草稿');
  server[0].content = '# 远端版本';
  await dialog.getByRole('button', { name: '重新读取' }).click();
  await page.getByRole('button', { name: '丢弃草稿并读取' }).click();
  await dialog.getByText('已读取服务器上的最新内容。').waitFor();
  check((await editor.inputValue()) === '# 远端版本', '未加载最新版本');
  await closeEdit();
  await edit('R2');
  check((await editor.inputValue()) === '# 草稿 R2', '读取一条影响其他草稿');
  await closeEdit();
  const newEditor = panel.getByLabel('新规则 · Markdown 内容');
  await panel.getByRole('button', { name: '新增规则' }).click();
  await newEditor.fill('# 新规则\n\n适用所有改动。');
  await edit('R2');
  conflict = false;
  await dialog.getByRole('button', { name: '保存规则' }).click();
  await dialog.waitFor({ state: 'hidden' });
  await panel.getByText('规则已保存，下一次评审生效。').waitFor();
  await panel.getByRole('button', { name: '新增规则' }).click();
  check(
    (await newEditor.inputValue()) === '# 新规则\n\n适用所有改动。',
    '保存其他规则丢弃新增草稿',
  );
  await panel.getByRole('button', { name: '保存规则' }).click();
  await edit('R7');
  check((await editor.inputValue()) === '# 新规则\n\n适用所有改动。', '编辑弹窗未加载保存内容');
  await page.screenshot({
    path: 'output/playwright/rule-edit-desktop.png',
    animations: 'disabled',
  });
  await page.setViewportSize({ width: 375, height: 812 });
  check(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= window.innerWidth,
    ),
    '375px 页面溢出',
  );
  await dialog.evaluate(element => Promise.all(element.getAnimations().map(animation => animation.finished)));
  const box = await dialog.boundingBox();
  check(box && box.x >= 0 && box.x + box.width <= 375, '375px 弹窗溢出');
  await page.screenshot({
    path: 'output/playwright/rule-edit-mobile.png',
    animations: 'disabled',
  });
  await closeEdit();
  await remove('R1');
  await page.getByRole('button', { name: /^取\s*消$/ }).click();
  check(server.length === 3, '取消删除仍生效');
  for (const id of ['R7', 'R1', 'R2']) {
    await remove(id);
    await page.getByRole('button', { name: '确认删除', exact: true }).click();
    await panel.getByText('规则已删除，下一次评审生效。').waitFor();
  }
  await panel.getByText(/暂无评审规范/).waitFor();
  check(server.length === 0, '未允许删空');

  const list = panel.getByRole('list', { name: '已保存规则' });
  server = Array.from({ length: 6 }, (_, i) => ({
    id: 'R' + (i + 1),
    content: '# 测试规则 ' + (i + 1),
  }));
  await page.setViewportSize({ width: 1440, height: 1000 });
  await panel.getByRole('button', { name: '刷新列表' }).click();
  await panel.getByText('已保存 6 / 20 条').waitFor();
  const { clientHeight, scrollHeight } = await list.evaluate((element) => ({
    clientHeight: element.clientHeight,
    scrollHeight: element.scrollHeight,
  }));
  check(scrollHeight > clientHeight, `6 条规则无法在区域内滚动（${scrollHeight}/${clientHeight}px）`);
  await list.hover();
  const scrollContainer = await list.elementHandle();
  await page.mouse.wheel(0, 20);
  await page.waitForFunction((element) => element.scrollTop > 0, scrollContainer, { timeout: 3000 });
  await page.mouse.wheel(0, -20);
  await page.waitForFunction((element) => element.scrollTop === 0, scrollContainer, { timeout: 3000 });

  server = Array.from({ length: 19 }, (_, i) => ({
    id: 'R' + (i + 1),
    content: '# 测试规则 ' + (i + 1),
  }));
  nextRuleId = 20;
  await page.reload();
  await panel.getByRole('button', { name: '管理规则' }).click();
  const add = panel.getByRole('button', { name: '新增规则' });
  await add.click();
  await newEditor.fill('# 第 20 条规则');
  await panel.getByRole('button', { name: '保存规则' }).click();
  await panel.getByText('已保存 20 / 20 条').waitFor();
  check(await add.isDisabled(), '达到 20 条仍可新增');

  for (const width of [1440, 375]) {
    await page.setViewportSize({ width, height: 812 });
    const toolbarTop = (await add.boundingBox()).y;
    check(await list.evaluate((element) => {
      element.scrollTop = element.scrollHeight;
      const last = element.lastElementChild.getBoundingClientRect();
      const bounds = element.getBoundingClientRect();
      return element.scrollTop > 0 && last.top >= bounds.top && last.bottom <= bounds.bottom + 1;
    }), width + 'px 无法滚动到最后一条规则');
    check((await add.boundingBox()).y === toolbarTop, '滚动列表时新增按钮跟着移动');
  }
  await remove('R20');
  await page.getByRole('button', { name: '确认删除', exact: true }).click();
  await panel.getByText('已保存 19 / 20 条').waitFor();
  check(await add.isEnabled(), '删除一条后未恢复新增');
  return (
    'PASS 编辑弹窗、草稿保护、409重读、增删、6 条规则滚轮、20 条上限及桌面与手机列表滚动；写请求 ' +
    writes.length
  );
}
