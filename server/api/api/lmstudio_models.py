"""Read LM Studio's native model metadata for the selected identifier."""


def lmstudio_on_alias(options: list, default: bool | str | None) -> str | None:
    """LM Studio's generic on uses the default tier when the model exposes one."""
    if "on" in options and isinstance(default, str) and default not in {"off", "on", "none"} and default in options:
        return default
    return None


async def lmstudio_reasoning_metadata(client, base, model, *, headers):
    response = await client.get(lmstudio_catalog_url(base), headers=headers, timeout=4)
    if response.status_code in {404, 405, 501}:
        return None
    response.raise_for_status()
    return lmstudio_catalog_reasoning(response.json(), model)


def lmstudio_catalog_url(base: str) -> str:
    return base.rstrip("/").removesuffix("/v1") + "/api/v1/models"


def lmstudio_catalog_reasoning(catalog: dict, model: str) -> dict | None:
    for entry in catalog.get("models", []):
        if not isinstance(entry, dict):
            continue
        aliases = [entry.get("key"), entry.get("id"), *(entry.get("variants") or []),
                   *(instance.get("id") for instance in (entry.get("loaded_instances") or [])
                     if isinstance(instance, dict))]
        if model in aliases:
            metadata = (entry.get("capabilities") or {}).get("reasoning")
            return metadata if isinstance(metadata, dict) else None
    return None
