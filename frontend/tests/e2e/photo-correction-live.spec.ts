import { randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { test, expect } from '@playwright/test';

type Photo = { id: string; status: string; improvementType: string | null };
type Listing = { id: string; version: number; status: string; result: unknown; photos: Photo[]; photoCorrectionRevision?: number };

type ChannelAssessment = {
  channelVersionId: string;
  channel: { id: string; name: string };
  score: number;
  why: { plus: boolean; text: string }[];
  howToImprove: string[];
  checklist: boolean[];
  checklistResults: { rule: string; passed: boolean }[];
  photos: { top: { photo_id: string; why: string }[]; rest: string[]; excluded: string[] };
};
type GenerationResult = { assessmentVersion: number; score?: number; channels: ChannelAssessment[] };

test('real Spring, PostgreSQL, fake AI: generate, correct and verify archived source slot', async ({ page }, testInfo) => {
  const request = page.request;
  const base = test.info().project.use.baseURL as string;
  const origin = new URL(base).origin;
  const login = `e2e-${randomUUID().replaceAll('-', '').slice(0, 24)}`;
  const auth = await request.post(`${base}/api/v1/auth/register`, { data: { login, password: 'PhotoCorrection-e2e-2026' } });
  expect(auth.status()).toBe(201);

  const created = await request.post(`${base}/api/v1/listings`, { data: { data: {
    deal: { type: 'sale', price: 5000000 }, object: { type: 'flat', totalArea: 50, roomsCount: 2 },
    location: { address: 'Санкт-Петербург, тестовый адрес' },
  } } });
  expect(created.status()).toBe(201);
  const initial = await created.json() as Listing;
  const sourceSeed = await readFile(new URL('../fixtures/living-room-corrected.jpg', import.meta.url));
  const sourceBytes = Buffer.from(await page.evaluate(async (encoded) => {
    const image = new Image();
    image.src = `data:image/jpeg;base64,${encoded}`;
    await image.decode();
    const canvas = document.createElement('canvas');
    canvas.width = image.naturalWidth; canvas.height = image.naturalHeight;
    const context = canvas.getContext('2d');
    if (!context) throw new Error('Canvas is unavailable');
    context.drawImage(image, 0, 0);
    context.fillStyle = '#f000f0'; context.fillRect(0, 0, 80, 80);
    const blob = await new Promise<Blob>((resolve, reject) => canvas.toBlob((value) => value ? resolve(value) : reject(new Error('JPEG encoding failed')), 'image/jpeg', 0.94));
    return [...new Uint8Array(await blob.arrayBuffer())];
  }, sourceSeed.toString('base64')));
  const uploaded = await request.post(`${base}/api/v1/listings/${initial.id}/photos`, { multipart: {
    expectedVersion: '1', file: { name: 'Гостиная.jpg', mimeType: 'image/jpeg', buffer: sourceBytes },
  } });
  expect(uploaded.status()).toBe(201);

  const waitForListing = async (condition: (listing: Listing) => boolean) => {
    await expect.poll(async () => {
      const response = await request.get(`${base}/api/v1/listings/${initial.id}`);
      if (!response.ok()) return false;
      const listing = await response.json() as Listing;
      return condition(listing) ? listing : false;
    }, { timeout: 90_000, intervals: [250, 500, 1000, 2000] }).toBeTruthy();
    return (await (await request.get(`${base}/api/v1/listings/${initial.id}`)).json()) as Listing;
  };
  const analyzed = await waitForListing((listing) => listing.photos[0]?.status === 'ready'
    && listing.photos[0]?.improvementType === 'clutter');

  const channelsResponse = await request.get(`${base}/api/v1/channels`);
  expect(channelsResponse.ok()).toBeTruthy();
  const channels = (await channelsResponse.json() as { items: { id: string }[] }).items;
  expect(channels.length).toBeGreaterThan(0);
  const generation = await request.post(`${base}/api/v1/listings/${initial.id}/generations`, {
    headers: { Origin: origin }, data: { expectedVersion: analyzed.version, channelIds: [channels[0]!.id] },
  });
  expect([200, 202]).toContain(generation.status());
  const generated = await waitForListing((listing) => listing.status === 'ready' && listing.result !== null);
  const sourceId = generated.photos[0]!.id;
  const sourceVersion = generated.version;

  await page.goto(`/app/listings/${initial.id}`);
  await expect(page.getByRole('button', { name: 'Исправить с ИИ: Гостиная.jpg' })).toBeVisible();
  await page.getByRole('button', { name: 'Исправить с ИИ: Гостиная.jpg' }).click();
  await expect(page.getByRole('heading', { name: 'Исправление фото' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Применить исправление' })).toBeVisible({ timeout: 90_000 });
  await expect(page.getByRole('img', { name: 'Исправленный вариант' })).toBeVisible();
  await page.screenshot({ path: testInfo.outputPath('correction-ready-comparison.png'), fullPage: true });
  await page.getByRole('button', { name: 'Применить исправление' }).click();

  const applied = await waitForListing((listing) => listing.version === sourceVersion + 1
    && listing.photoCorrectionRevision === (generated.photoCorrectionRevision ?? 0) + 2
    && listing.photos.length === generated.photos.length && listing.photos[0]?.id !== sourceId
    && listing.photos[0]?.status === 'ready');
  expect(applied.status).toBe('draft');
  expect(applied.result).toEqual(generated.result);
  expect(applied.photos[0]?.status).toBe('ready');
  expect(applied.photos[0]?.improvementType).toBeNull();
  expect(applied.photoCorrectionRevision).toBe((generated.photoCorrectionRevision ?? 0) + 2);
  const archivedSource = await request.get(`${base}/api/v1/listings/${initial.id}/photos/${sourceId}/content`);
  const correctedContent = await request.get(`${base}/api/v1/listings/${initial.id}/photos/${applied.photos[0]!.id}/content`);
  expect(archivedSource.status()).toBe(200);
  expect(await archivedSource.body()).toEqual(sourceBytes);
  expect(correctedContent.status()).toBe(200);
  expect(await correctedContent.body()).not.toEqual(sourceBytes);
  await page.reload();
  await expect(page.getByText('Загружаем меню')).toHaveCount(0);
  await expect(page.getByText('Результат устарел')).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Исправление фото' })).toHaveCount(0);
  await page.screenshot({ path: testInfo.outputPath('correction-applied-stale-result.png'), fullPage: true });
});

test('real Spring, PostgreSQL, fake AI: channel assessments persist independently and render in tabs', async ({ page }) => {
  const request = page.request;
  const base = test.info().project.use.baseURL as string;
  const origin = new URL(base).origin;
  const login = `assessment-${randomUUID().replaceAll('-', '').slice(0, 18)}`;
  const auth = await request.post(`${base}/api/v1/auth/register`, {
    data: { login, password: 'PhotoAssessment-e2e-2026' },
  });
  expect(auth.status()).toBe(201);

  const created = await request.post(`${base}/api/v1/listings`, { data: { data: {
    deal: { type: 'sale', price: 5000000 },
    object: { type: 'flat', totalArea: 50, roomsCount: 2 },
    location: { address: 'Санкт-Петербург, тестовый адрес' },
  } } });
  expect(created.status()).toBe(201);
  const listing = await created.json() as Listing;
  const fixture = await readFile(new URL('../fixtures/living-room-corrected.jpg', import.meta.url));
  let version = listing.version;
  for (const [index, filename] of ['Комната.jpg', 'Кухня.jpg', 'Спальня.jpg'].entries()) {
    const upload = await request.post(`${base}/api/v1/listings/${listing.id}/photos`, { multipart: {
      expectedVersion: String(version),
      file: { name: filename, mimeType: 'image/jpeg', buffer: fixture },
    } });
    expect(upload.status(), `photo ${index + 1} upload`).toBe(201);
    version += 1;
  }

  const waitForListing = async (condition: (value: Listing) => boolean) => {
    await expect.poll(async () => {
      const response = await request.get(`${base}/api/v1/listings/${listing.id}`);
      if (!response.ok()) return false;
      const value = await response.json() as Listing;
      return condition(value) ? value : false;
    }, { timeout: 90_000, intervals: [250, 500, 1000, 2000] }).toBeTruthy();
    return await (await request.get(`${base}/api/v1/listings/${listing.id}`)).json() as Listing;
  };
  const ready = await waitForListing((value) => value.photos.length === 3
    && value.photos.every((photo) => photo.status === 'ready'));
  const channelResponse = await request.get(`${base}/api/v1/channels`);
  expect(channelResponse.ok()).toBeTruthy();
  const available = (await channelResponse.json() as { items: { id: string; name: string }[] }).items;
  expect(available.length).toBeGreaterThanOrEqual(2);
  const selected = available.slice(0, 2);
  const started = await request.post(`${base}/api/v1/listings/${listing.id}/generations`, {
    headers: { Origin: origin },
    data: { expectedVersion: ready.version, channelIds: selected.map(({ id }) => id) },
  });
  expect([200, 202]).toContain(started.status());
  const generated = await waitForListing((value) => value.status === 'ready' && value.result !== null);
  const result = generated.result as GenerationResult;
  expect(result.assessmentVersion).toBe(2);
  expect(result).not.toHaveProperty('score');
  expect(result.channels).toHaveLength(2);
  expect(result.channels.map(({ channel }) => channel.id)).toEqual(selected.map(({ id }) => id));
  expect(result.channels.map(({ score }) => score)).toEqual([82, 69]);
  expect(result.channels[0]!.why).not.toEqual(result.channels[1]!.why);
  expect(result.channels[0]!.howToImprove[0]).not.toBe(result.channels[1]!.howToImprove[0]);
  expect(result.channels[0]!.checklistResults.map(({ passed }) => passed))
    .toEqual(result.channels[0]!.checklist);
  for (const channel of result.channels) {
    expect(channel.checklistResults.length).toBeGreaterThan(0);
    expect(channel.checklistResults.every(({ rule }) => rule.trim().length > 0)).toBe(true);
    const planned = [
      ...channel.photos.top.map(({ photo_id }) => photo_id),
      ...channel.photos.rest,
      ...channel.photos.excluded,
    ];
    expect(new Set(planned).size).toBe(planned.length);
    expect(planned.every((id) => generated.photos.some((photo) => photo.id === id))).toBe(true);
    expect(channel.checklistResults).toHaveLength(channel.checklist.length);
  }
  expect(result.channels[0]!.photos).not.toEqual(result.channels[1]!.photos);

  await page.goto(`/app/listings/${listing.id}`);
  const section = page.getByRole('region', { name: 'Результат', exact: true });
  for (const channel of result.channels) {
    await section.getByRole('tab', { name: channel.channel.name }).click();
    const panel = section.getByRole('tabpanel', { name: channel.channel.name });
    await expect(panel.getByText(String(channel.score), { exact: true })).toBeVisible();
    const reasons = panel.getByRole('list', { name: 'Причины оценки' });
    for (const reason of channel.why) await expect(reasons.getByText(reason.text)).toBeVisible();
    const advice = panel.getByRole('list', { name: 'Что улучшить' });
    for (const item of channel.howToImprove) await expect(advice.getByText(item)).toBeVisible();
    const checklist = panel.getByRole('list', { name: 'Проверка требований площадки' });
    for (const item of channel.checklistResults) await expect(checklist.getByText(item.rule)).toBeVisible();
    const topPhotos = panel.getByRole('list', { name: 'Рекомендованные фотографии' });
    for (const photo of channel.photos.top) await expect(topPhotos.getByText(photo.why)).toBeVisible();
  }
});
