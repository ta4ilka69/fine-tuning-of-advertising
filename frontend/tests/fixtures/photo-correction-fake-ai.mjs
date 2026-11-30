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
    const isEditedPhoto = prompt.includes(image.toString('base64'));
    const content = schema === 'photo_analysis'
      ? { quality: isEditedPhoto ? 3 : 2, quality_reason: isEditedPhoto ? 'Кадр готов для объявления.' : 'На столе есть лишний предмет.', scene: 'Гостиная',
        description: 'Светлая гостиная с диваном и журнальным столиком.',
        improvements: isEditedPhoto ? [] : [{ type: 'clutter', can_improve: true, edit_instruction: 'Убрать кружку со столика.' }] }
      : schema === 'ad_generation_result'
        ? { score: 80, why: [{ plus: true, text: 'Указана площадь.' }, { plus: true, text: 'Есть фотография.' }, { plus: false, text: 'Можно добавить детали.' }],
          how_to_improve: ['Добавить подробности.'], channels: [{ channel_id: channelId,
            titles: ['Светлая квартира'], text: 'Квартира с площадью и удобной планировкой.', checklist: [],
            photos: { top: [], rest: photoId ? [photoId] : [], excluded: [] } }] }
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
