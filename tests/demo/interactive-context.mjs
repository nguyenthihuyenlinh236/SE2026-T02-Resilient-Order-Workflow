import assert from 'node:assert/strict';
import { cartObserverScript } from './interactive-browser.mjs';

export function interactiveContext(tab, origin) {
  const world = 'row-demo-cart-v1';
  const contexts = new Map();

  async function install() {
    await tab('Page.enable', {});
    await tab('Runtime.enable', {});
    await tab('Page.addScriptToEvaluateOnNewDocument', {
      source: cartObserverScript(),
      worldName: world
    });
  }

  function accept(message) {
    const { method, params } = message;

    if (method === 'Runtime.executionContextsCleared') {
      contexts.clear();
    }

    if (method === 'Runtime.executionContextDestroyed') {
      contexts.delete(params.executionContextId);
    }

    if (method === 'Runtime.executionContextCreated') {
      const context = params.context;
      if (context.name === world &&
          context.auxData?.isDefault === false &&
          context.auxData?.frameId) {
        contexts.set(context.id, context);
      }
    }
  }

  async function contextId() {
    const { frameTree } = await tab('Page.getFrameTree', {});
    const frame = frameTree.frame;

    assert.equal(new URL(frame.url).origin, origin);

    const matches = [...contexts.values()].filter(
      context => context.auxData.frameId === frame.id
    );

    assert.equal(matches.length, 1, 'Missing or ambiguous cart context');

    return matches[0].id;
  }

  async function takeCart() {
    const reply = await tab('Runtime.evaluate', {
      contextId: await contextId(),
      expression: 'window.__demoTakeCart()',
      returnByValue: true
    });

    assert.ok(!reply.exceptionDetails, 'Cart snapshot failed');
    return reply.result.value;
  }

  return { install, accept, takeCart, contextId };
}
