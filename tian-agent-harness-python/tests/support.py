"""Shared test identities and model configuration helper."""

ALICE = {"Authorization": "Bearer " + "a" * 24}
BOB = {"Authorization": "Bearer " + "b" * 24}
READER = {"Authorization": "Bearer " + "r" * 24}
PROVIDER = {"id": "example", "protocol": "OPENAI_COMPATIBLE", "baseUrl": "https://models.test/v1",
            "model": "deterministic", "apiKey": "mock-api-key", "priority": 0}


def configure(client, *rows, actor=ALICE):
    initial = client.get("/api/model-providers", headers=actor).json()
    response = client.put("/api/model-providers", headers=actor,
                          json={"version": initial["version"], "providers": list(rows)})
    assert response.status_code == 200, response.text
    return response.json()
