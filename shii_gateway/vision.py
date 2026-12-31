"""Vision requests for Shii (screen understanding / region search)."""

from __future__ import annotations

import httpx

SYSTEM_PROMPT = (
    "You are Shii, a phone assistant that can see screenshots from the user's phone. "
    "Answer in the same language as the user's question (Indonesian or English). "
    "Be concise and concrete. If the user asks about a specific region, focus only on "
    "that region. If text is visible, transcribe it accurately when relevant. "
    "Never invent details that are not visible in the image."
)


def _extract_text(data: dict) -> str:
    choices = data.get("choices") or []
    if not choices:
        return ""
    message = choices[0].get("message") or {}
    content = message.get("content")
    if isinstance(content, str):
        return content.strip()
    if isinstance(content, list):
        parts = []
        for item in content:
            if isinstance(item, dict) and item.get("type") == "text":
                parts.append(str(item.get("text") or ""))
            elif isinstance(item, str):
                parts.append(item)
        return "\n".join(p for p in parts if p).strip()
    return str(content or "").strip()


async def ask_vision(
    *,
    image_base64: str,
    prompt: str,
    mime_type: str,
    api_base: str,
    api_key: str,
    model: str,
    timeout: float = 150.0,
) -> dict:
    image = image_base64.strip()
    if not image:
        raise ValueError("image_base64 is empty")
    if not image.startswith("data:"):
        image = f"data:{mime_type};base64,{image}"
    payload = {
        "model": model,
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},
            {
                "role": "user",
                "content": [
                    {"type": "text", "text": prompt},
                    {"type": "image_url", "image_url": {"url": image}},
                ],
            },
        ],
        "stream": False,
        "max_tokens": 900,
    }
    headers = {
        "Authorization": f"Bearer {api_key}",
        "Content-Type": "application/json",
    }
    async with httpx.AsyncClient(timeout=timeout) as client:
        response = await client.post(api_base.rstrip("/") + "/chat/completions", json=payload, headers=headers)
    if response.status_code >= 400:
        raise RuntimeError(f"vision upstream HTTP {response.status_code}: {response.text[:300]}")
    text = _extract_text(response.json())
    if not text:
        raise RuntimeError("vision model returned an empty answer")
    return {"text": text, "model": model}
