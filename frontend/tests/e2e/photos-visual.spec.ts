import { fileURLToPath } from 'node:url';
import type { BrowserContext, Page } from '@playwright/test';
import { test, expect } from './login-fixture';
import { startSessionServer } from './session-server';
import { listingDetails } from '../fixtures/listings';

async function photoQualityScenario(page: Page, context: BrowserContext, loginServer: Awaited<ReturnType<typeof startSessionServer>>, width: number, capture: boolean) {
  const detail = listingDetails();
  const original = detail.photos[0]!;
  const photos = [
    { fileName: 'Гостиная.jpg', quality: 'good', qualityReason: 'Комната хорошо освещена, видна планировка.' },
    { fileName: 'Кухня.jpg', quality: 'needs_fix', qualityReason: 'Переснимите комнату днём. Откройте шторы и снимайте из угла, чтобы в кадр вошло больше пространства.' },
    { fileName: 'Спальня.jpg', quality: 'unfit', qualityReason: 'Снимок размыт, детали объекта неразличимы.' },
    { fileName: 'Прихожая.jpg', quality: null, qualityReason: null },
  ].map((assessment, index) => {
    const id = original.id.slice(0, -1) + (index + 1);
    return { ...original, ...assessment, id,
      contentUrl: original.contentUrl.replace(original.id, id),
      thumbnailUrl: original.thumbnailUrl.replace(original.id, id) };
  });
  const [livingRoom, kitchen] = photos;
  const channel = detail.result!.channels[0]!;
  loginServer.controls.detail = { ...detail, photos, result: { channels: [{
    ...channel,
    photoIds: [livingRoom!.id, kitchen!.id],
    photos: { top: [{ photo_id: livingRoom!.id, why: 'Видна зона отдыха' }] },
  }] } };
  await context.addCookies([{ name: 'session', value: 'test-session', url: `${loginServer.url}/api/v1` }]);
  await page.setViewportSize({ width, height: 900 });
  await page.goto(`${loginServer.url}/app/listings/${detail.id}`);
  await expect(page.getByRole('button', { name: /Меню пользователя/ })).toBeVisible();
  await page.evaluate(() => document.fonts.ready);
  await page.mouse.move(width - 1, 0);

  const uploaded = page.getByRole('list', { name: 'Загруженные фотографии', exact: true });
  await expect(uploaded.getByRole('listitem')).toHaveCount(4);
  for (const [index, photo] of photos.entries()) {
    const item = uploaded.getByRole('listitem').nth(index);
    await expect(item.getByText(photo.fileName, { exact: true })).toBeVisible();
    if (photo.quality === 'good') {
      await expect(item.getByText('Хорошее фото', { exact: true })).toBeVisible();
      await expect(item.getByText(photo.qualityReason!, { exact: true })).toBeVisible();
    } else if (photo.quality === 'needs_fix') {
      await expect(item.getByText('Можно улучшить', { exact: true })).toBeVisible();
      await expect(item.getByText(photo.qualityReason!, { exact: true })).toBeVisible();
    } else if (photo.quality === 'unfit') {
      await expect(item.getByText('Не подходит', { exact: true })).toBeVisible();
      await expect(item.getByText(photo.qualityReason!, { exact: true })).toBeVisible();
    }
  }

  const recommended = page.getByRole('list', { name: 'Рекомендованные фотографии', exact: true });
  await expect(recommended.getByRole('listitem')).toHaveCount(2);
  for (const [index, photo] of [livingRoom!, kitchen!].entries()) {
    const item = recommended.getByRole('listitem').nth(index);
    await expect(item).toHaveAttribute('data-order', String(index + 1));
    const preview = item.getByRole('img', { name: photo.fileName });
    await expect(preview).toBeVisible();
    await preview.scrollIntoViewIfNeeded();
    await expect(item.getByText(photo.quality === 'good' ? 'Хорошее фото' : 'Можно улучшить', { exact: true })).toBeVisible();
    await expect(item.getByText(photo.qualityReason!, { exact: true })).toBeVisible();
    await expect.poll(() => preview.evaluate((image) => (image as HTMLImageElement).naturalWidth)).toBeGreaterThan(0);
  }
  await expect(recommended.getByText('Видна зона отдыха', { exact: true })).toBeVisible();

  await expect(page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).resolves.toBe(true);
  for (const [name, filename] of [
    ['Загруженные фотографии', 'photos-quality'],
    ['Рекомендованные фотографии', 'photos-quality-recommendations'],
  ] as const) {
    const list = page.getByRole('list', { name, exact: true });
    await list.scrollIntoViewIfNeeded();
    await expect.poll(() => list.locator('img').evaluateAll((images) =>
      images.every((image) => image instanceof HTMLImageElement && image.complete && image.naturalWidth > 0))).toBe(true);
    if (capture) {
      await expect(list).toHaveScreenshot(`${filename}-${width}.png`);
    }
  }
}

test.describe.configure({ retries: 0 });
for (const state of ['empty', 'desktop', 'mobile', 'narrow', 'processing', 'failed', 'limit', 'errors'] as const) {
  test(`фотографии ${state} @visual`, async ({ page, context, loginServer }) => {
    await context.addCookies([{ name: 'session', value: 'test-session', url: `${loginServer.url}/api/v1` }]);
    await page.setViewportSize({ width: state === 'mobile' ? 390 : state === 'narrow' ? 320 : 1440, height: 900 });
    const detail = listingDetails();
    if (state === 'processing' || state === 'failed') detail.status = 'draft';
    const count = state === 'empty' || state === 'errors' ? 0 : state === 'limit' ? 20 : 3;
    detail.photos = Array.from({ length: count }, (_, index) => {
      const id = `70792597-4a2a-4ddb-9d00-${String(index + 1).padStart(12, '0')}`;
      const status = state === 'processing' && index > 0 ? 'processing' : state === 'failed' && index === 2 ? 'failed' : 'ready';
      return { ...detail.photos[0]!, id, fileName: ['Гостиная.jpg', 'Кухня.png', 'Спальня.jpg'][index % 3]!, status,
        contentUrl: `/api/v1/listings/${detail.id}/photos/${id}/content`, thumbnailUrl: status === 'ready' ? `/api/v1/listings/${detail.id}/photos/${id}/thumbnail` : null,
        error: status === 'failed' ? { type: 'about:blank', title: 'Ошибка обработки', status: 422, code: 'PHOTO_PROCESSING_FAILED', requestId: id } : null };
    }) as typeof detail.photos;
    loginServer.controls.detail = detail;
    await page.goto(`${loginServer.url}/app/listings/${detail.id}`);
    await expect(page.getByRole('heading', { name: `Фото · ${count} из 20` })).toBeVisible();
    if (state === 'errors') {
      await page.getByLabel('Фотографии объявления', { exact: true }).setInputFiles([
        { name: 'Слишком большой.jpg', mimeType: 'image/jpeg', buffer: Buffer.alloc(15000001) },
        { name: 'Пустой.png', mimeType: 'image/png', buffer: Buffer.alloc(0) },
        { name: 'Неподдерживаемый.heic', mimeType: 'image/heic', buffer: Buffer.from('heic') },
      ]);
      await expect(page.getByText('Файл пустой.')).toBeVisible();
    }
    await page.evaluate(() => document.fonts.ready);
    await expect(page.getByRole('button', { name: /Меню пользователя/ })).toBeVisible();
    await expect(page).toHaveScreenshot(`photos-${state}.png`, { fullPage: true, stylePath: [
      fileURLToPath(new URL('../fixtures/hide-generation.css', import.meta.url)),
      fileURLToPath(new URL('../fixtures/hide-result.css', import.meta.url)),
    ] });
  });
}

for (const width of [320, 1440]) {
  test(`оценки и порядок фотографий работают на ширине ${width} px`, async ({ page, context, loginServer }) => {
    await photoQualityScenario(page, context, loginServer, width, false);
  });
  test(`эталон оценок фотографий на ширине ${width} px @visual`, async ({ page, context, loginServer }) => {
    await photoQualityScenario(page, context, loginServer, width, true);
  });
}
