"""KNU conversation storage and authenticated student scope."""
from db import conversations
from api.deps import portal_student_id


class KnuConversationProvider:
    async def search(self,owner,query,limit):
        return await conversations.search_conversations(owner,query,limit)

    async def read(self,owner,key):
        try:return await conversations.get_conversation(owner,key)
        except conversations.ConversationMissing:return None


def current_owner():
    from interfaces.mcp.server import _MCP_PRINCIPAL
    return portal_student_id(_MCP_PRINCIPAL.get() or '')
