import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';

const image = await readFile(new URL('./living-room-corrected.jpg', import.meta.url));
const server = createServer(async (request, response) => {
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  const body = Buffer.concat(chunks).toString('utf8');

  response.setHeader('content-type', 'application/json');
  if (request.method === 'POST' && request.url === '/v1/chat/completions') {
    const input = JSON.parse(body);
    const schema = input.response_format?.json_schema?.name;
    const prompt = (input.messages ?? []).map((message) => typeof message.content === 'string'
      ? message.content : JSON.stringify(message.content ?? '')).join('\n');
    const channelId = prompt.match(/"channel_id"\s*:\s*"([0-9a-f-]{36})"/i)?.[1] ?? '';
    const photoId = prompt.match(/"photo_id"\s*:\s*"([0-9a-f-]{36})"/i)?.[1] ?? '';
    const jsonArrayAfter = (label) => {
      const marker = prompt.indexOf(label);
      const start = prompt.indexOf('[', marker);
      if (marker < 0 || start < 0) return [];
      let depth = 0;
      let quoted = false;
      let escaped = false;
      for (let index = start; index < prompt.length; index += 1) {
        const char = prompt[index];
        if (quoted) {
          if (escaped) escaped = false;
          else if (char === '\\') escaped = true;
          else if (char === '"') quoted = false;
        } else if (char === '"') quoted = true;
        else if (char === '[') depth += 1;
        else if (char === ']' && --depth === 0) return JSON.parse(prompt.slice(start, index + 1));
      }
      return [];
    };
    const requestedChannels = jsonArrayAfter('Площадки (channel_id');
    const requestedPhotos = jsonArrayAfter('Фотографии (только выбор порядка');
    const isEditedPhoto = prompt.includes(image.toString('base64'));
    const content = schema === 'photo_analysis'
      ? { quality: isEditedPhoto ? 3 : 2, quality_reason: isEditedPhoto ? 'Кадр готов для объявления.' : 'На столе есть лишний предмет.', scene: 'Гостиная',
        description: 'Светлая гостиная с диваном и журнальным столиком.',
        improvements: isEditedPhoto ? [] : [{ type: 'clutter', can_improve: true, edit_instruction: 'Убрать кружку со столика.' }] }
      : schema === 'ad_generation_result'
        ? { channels: (requestedChannels.length ? requestedChannels : [{ channel_id: channelId, checklist: [] }]).map((channel, index) => {
          const photoIds = requestedPhotos.map((photo) => photo.photo_id).filter(Boolean);
          const topIndex = photoIds.length > 1 ? index % (photoIds.length - 1) : 0;
          const top = photoIds.length ? [photoIds[topIndex] ?? photoIds[0]] : [];
          const excluded = photoIds.length >= 3 ? [photoIds.at(-1)] : [];
          const rest = photoIds.filter((id) => !top.includes(id) && !excluded.includes(id));
          return { channel_id: channel.channel_id, titles: [`${channel.name ?? 'Светлая квартира'} ${index + 1}`],
            text: `Квартира с площадью и удобной планировкой. Вариант ${index + 1}.`, score: 82 - index * 13,
            why: [{ plus: true, text: `Есть площадь для ${channel.name ?? 'площадки'}.` },
              { plus: true, text: 'Есть фотография.' }, { plus: false, text: `Можно уточнить детали ${index + 1}.` }],
            how_to_improve: [`Добавить подробности для ${channel.name ?? 'площадки'} ${index + 1}.`],
            checklist: (channel.checklist ?? []).map((_, ruleIndex) => ruleIndex === 0),
            photos: { top: top.map((id) => ({ photo_id: id, why: `Кадр ${index + 1} лучше подходит площадке.` })),
              rest, excluded } };
        }) }
        : null;
    if (content) {
      response.writeHead(200);
      response.end(JSON.stringify({ choices: [{ message: { content: JSON.stringify(content) } }] }));
      return;
    }
  }
  if (request.method === 'POST' && request.url === '/v1/images') {
    response.writeHead(200);
    response.end(JSON.stringify({ data: [{ b64_json: image.toString('base64') }] }));
    return;
  }
  response.writeHead(404);
  response.end(JSON.stringify({ error: { message: 'Unknown fake provider request' } }));
});

server.listen(8080, '0.0.0.0');
