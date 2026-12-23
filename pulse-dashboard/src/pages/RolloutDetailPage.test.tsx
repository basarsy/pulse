import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { otaApi } from '../api/endpoints';
import type { Campaign } from '../api/types';
import { LiveContext } from '../context/live';
import { flush, render } from '../test/render';
import RolloutDetailPage from './RolloutDetailPage';

const subscribe = () => () => undefined;

const page = (connected: boolean) => (
  <LiveContext.Provider value={{ connected, subscribe }}>
    <MemoryRouter initialEntries={['/rollouts/r1']}>
      <Routes><Route path="/rollouts/:id" element={<RolloutDetailPage />} /></Routes>
    </MemoryRouter>
  </LiveContext.Provider>
);

const rollout = (status: Campaign['status'], version: number) => ({
  id: 'r1', version, status, targetModel: 'Pulse Aurora', softwareVersion: { id: 'v1', versionLabel: 'v1.2.0' },
  stages: [], currentStageIndex: 0, failureThresholdPercent: 10, createdAt: '2026-01-01T00:00:00Z',
  vehiclesInstalled: 0, vehiclesFailed: 0, vehiclesTimedOut: 0, totalVehiclesTargeted: 4,
}) as unknown as Campaign;

describe('RolloutDetailPage', () => {
  let unmount: () => void = () => undefined;

  beforeEach(() => {
    vi.spyOn(otaApi, 'campaignVehicles').mockResolvedValue([]);
  });

  afterEach(() => {
    unmount();
    vi.restoreAllMocks();
  });

  it('shows what changed while the live connection was down', async () => {
    const load = vi.spyOn(otaApi, 'campaign').mockResolvedValue(rollout('IN_PROGRESS', 1));
    const view = await render(page(true));
    unmount = view.unmount;
    await flush();
    expect(view.container.textContent).toContain('In progress');

    await view.rerender(page(false));
    load.mockResolvedValue(rollout('PAUSED', 2));
    await view.rerender(page(true));
    await flush();

    expect(view.container.textContent).toContain('Paused');
    expect(otaApi.campaignVehicles).toHaveBeenCalledTimes(2);
  });

  it('keeps the rollout on screen when that reload fails', async () => {
    const load = vi.spyOn(otaApi, 'campaign').mockResolvedValue(rollout('IN_PROGRESS', 1));
    const view = await render(page(true));
    unmount = view.unmount;
    await flush();

    await view.rerender(page(false));
    load.mockRejectedValue(new Error('Server unavailable'));
    await view.rerender(page(true));
    await flush();

    expect(view.container.textContent).toContain('Pulse Aurora');
    expect(view.container.textContent).toContain('Server unavailable');
  });
});
