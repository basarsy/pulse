import { afterEach, describe, expect, it } from 'vitest';
import { flush, render } from '../test/render';
import { useAsync } from './useAsync';

/** A load whose result the test decides, and when. */
function deferred() {
  let resolve: (value: string) => void = () => undefined;
  const promise = new Promise<string>(r => { resolve = r; });
  return { promise, resolve };
}

const pending = new Map<string, ReturnType<typeof deferred>>();
function load(id: string) {
  const d = deferred();
  pending.set(id, d);
  return d.promise;
}

function Vehicle({ id }: { id: string }) {
  const { data } = useAsync(() => load(id), [id]);
  return <span>{data ?? 'loading'}</span>;
}

describe('useAsync', () => {
  let unmount: () => void = () => undefined;
  afterEach(() => {
    unmount();
    pending.clear();
  });

  it('ignores a slower load for the previous deps', async () => {
    const view = await render(<Vehicle id="A" />);
    unmount = view.unmount;
    await view.rerender(<Vehicle id="B" />);

    pending.get('B')!.resolve('vehicle B');
    await flush();
    pending.get('A')!.resolve('vehicle A');
    await flush();

    expect(view.container.textContent).toBe('vehicle B');
  });

  it('does not show the previous deps\' data while the new load runs', async () => {
    const view = await render(<Vehicle id="A" />);
    unmount = view.unmount;
    pending.get('A')!.resolve('vehicle A');
    await flush();
    expect(view.container.textContent).toBe('vehicle A');

    await view.rerender(<Vehicle id="B" />);

    expect(view.container.textContent).toBe('loading');
  });
});
