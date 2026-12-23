import { afterEach, describe, expect, it, vi } from 'vitest';
import { render } from '../test/render';
import { LiveContext, useTopic } from './live';

const subscribe = () => () => undefined;

describe('useTopic', () => {
  let unmount: () => void = () => undefined;
  afterEach(() => unmount());

  function Page({ catchUp }: { catchUp: () => void }) {
    useTopic('/topic/a', () => undefined, catchUp);
    return null;
  }

  const page = (connected: boolean, catchUp: () => void) => (
    <LiveContext.Provider value={{ connected, subscribe }}><Page catchUp={catchUp} /></LiveContext.Provider>
  );

  // Updates sent while the connection was down are never sent again.
  it('catches up on every reconnect', async () => {
    const catchUp = vi.fn();
    const view = await render(page(true, catchUp));
    unmount = view.unmount;
    expect(catchUp).not.toHaveBeenCalled(); // the page's own first load covers this

    await view.rerender(page(false, catchUp));
    expect(catchUp).not.toHaveBeenCalled();
    await view.rerender(page(true, catchUp));
    expect(catchUp).toHaveBeenCalledTimes(1);

    await view.rerender(page(false, catchUp));
    await view.rerender(page(true, catchUp));
    expect(catchUp).toHaveBeenCalledTimes(2);
  });

  // The page loaded before the subscription existed, so an update in between was missed too.
  it('catches up on the first connection if the page opened before it', async () => {
    const catchUp = vi.fn();
    const view = await render(page(false, catchUp));
    unmount = view.unmount;

    await view.rerender(page(true, catchUp));

    expect(catchUp).toHaveBeenCalledTimes(1);
  });
});
