import { act, type ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';

// Tells React these renders run inside act(), so effects and updates are flushed before asserting.
(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

interface Rendered {
  container: HTMLElement;
  rerender: (ui: ReactNode) => Promise<void>;
  unmount: () => void;
}

/** Renders into a detached container; call `unmount` when done. */
export async function render(ui: ReactNode): Promise<Rendered> {
  const container = document.createElement('div');
  let root: Root | undefined;
  await act(async () => {
    root = createRoot(container);
    root.render(ui);
  });
  return {
    container,
    rerender: next => act(async () => root?.render(next)),
    unmount: () => act(() => root?.unmount()),
  };
}

/** Lets pending promises (and the state updates they cause) settle. */
export async function flush(): Promise<void> {
  await act(async () => {
    await new Promise(resolve => setTimeout(resolve, 0));
  });
}
