import { beforeEach, describe, expect, it, vi } from 'vitest';
import { vehicleApi } from './endpoints';
import { tokens } from './tokens';

function json(status: number, body: unknown = {}): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

describe('vehicleApi', () => {
  const fetchMock = vi.fn();

  beforeEach(() => {
    localStorage.clear();
    tokens.clear();
    fetchMock.mockReset();
    vi.stubGlobal('fetch', fetchMock);
  });

  function lastCall() {
    const [url, init] = fetchMock.mock.calls[0];
    return { url: String(url), method: init.method, body: JSON.parse(init.body) };
  }

  it('claim posts the VIN and the code as typed', async () => {
    fetchMock.mockResolvedValue(json(200, { id: 'v1' }));
    await vehicleApi.claim('  plsldemo000000001 ', '7k2q m9xd');
    expect(lastCall()).toEqual({
      url: '/api/v1/vehicles/claim',
      method: 'POST',
      body: { vin: 'PLSLDEMO000000001', claimCode: '7k2q m9xd' },
    });
  });

  it('register returns the vehicle together with its claim code', async () => {
    fetchMock.mockResolvedValue(json(201, { vehicle: { id: 'v1', vin: 'V' }, claimCode: '7K2Q-M9XD' }));
    const result = await vehicleApi.register('V', 'Pulse Lumen', 2026);
    expect(result.claimCode).toBe('7K2Q-M9XD');
    expect(result.vehicle.id).toBe('v1');
    expect(lastCall().url).toBe('/api/v1/vehicles');
  });
});
