import unittest
from unittest.mock import AsyncMock
from interactive import respond


class Requests(unittest.IsolatedAsyncioTestCase):
    async def test_approval_requires_click(self):
        ask = AsyncMock(side_effect=[None, "ok", None, "ok"])
        for decision in ("decline", "accept"):
            r = await respond("item/commandExecution/requestApproval", {"command":"test"}, ask)
            self.assertEqual(r["decision"], decision)
        permissions = {"network":{"enabled":True}}
        for expected in ({}, permissions):
            r = await respond("item/permissions/requestApproval", {"permissions":permissions}, ask)
            self.assertEqual(r, {"scope":"turn", "permissions":expected})

    async def test_input_and_mcp(self):
        ask = AsyncMock(side_effect=["A", '{"choice":1}', None])
        q = dict(id="q", header="Header", question="Choose", isSecret=True)
        r = await respond("item/tool/requestUserInput", {"questions":[q]}, ask)
        self.assertEqual(r["answers"]["q"]["answers"], ["A"])
        self.assertEqual(ask.await_args.args[1], "secret")
        form = dict(serverName="test", message="Choose", mode="form", requestedSchema={})
        r = await respond("mcpServer/elicitation/request", form, ask)
        self.assertEqual(r, dict(action="accept", content={"choice":1}))
        r = await respond("mcpServer/elicitation/request", form, ask)
        self.assertEqual(r, dict(action="cancel"))
