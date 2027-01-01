"""
OpenAI SDK implementation for text generation
"""
import logging
import time
import uuid
import httpx
from openai import DefaultHttpxClient, OpenAI
from .base import TextProvider, strip_think_tags
from config import get_config
from ..image import image_policy

logger = logging.getLogger(__name__)


class OpenAITextProvider(TextProvider):
    """Text generation using OpenAI SDK (compatible with Gemini via proxy)"""
    
    def __init__(self, api_key: str, api_base: str = None, model: str = "gemini-3-flash-preview",
                 provider_routing: dict = None, no_redirects: bool = False):
        """
        Initialize OpenAI text provider
        
        Args:
            api_key: API key
            api_base: API base URL (e.g., https://aihubmix.com/v1)
            model: Model name to use
            no_redirects: [checkba] refuse redirects (the user's own account); default = SDK behaviour
        """
        self.is_website_gateway = bool(api_key and api_key.startswith("awdai_"))
        client_cls = globals().get("DefaultHttpxClient")
        httpx_mod = globals().get("httpx")
        http_client = None
        if self.is_website_gateway and client_cls is not None and httpx_mod is not None:
            # Website gateway: never reuse idle keep-alive connections and never follow redirects (dev-board#3172).
            http_client = client_cls(
                follow_redirects=False,
                limits=httpx_mod.Limits(max_keepalive_connections=0, keepalive_expiry=0),
                headers={"Connection": "close"},
            )
        elif client_cls is not None:
            # [checkba] dev-board#3198: the SDK repeats a 502 by itself; the hook stops that one
            http_client = client_cls(event_hooks=image_policy.NO_RESEND_HOOKS,
                                     **({'follow_redirects': False} if no_redirects else {}))
        self.client = OpenAI(
            api_key=api_key,
            base_url=api_base,
            timeout=get_config().OPENAI_TIMEOUT,  # set timeout from config
            # Website gateway may still be settling a failed delivery; never repeat that paid request.
            max_retries=0 if self.is_website_gateway else get_config().OPENAI_MAX_RETRIES,
            **({'http_client': http_client} if http_client is not None else {})
        )
        self.model = model
        # [checkba] OpenRouter provider routing from the main backend (zero-data-retention / preferred hosts).
        # Sent verbatim as the request's "provider" object; None = request unchanged.
        self.provider_routing = provider_routing
    
    def generate_text(self, prompt: str, thinking_budget: int = 0) -> str:
        """
        Generate text using OpenAI SDK
        
        Args:
            prompt: The input prompt
            thinking_budget: Not used in OpenAI format, kept for interface compatibility (0 = default)
            
        Returns:
            Generated text
        """
        kwargs = {"extra_body": {"provider": self.provider_routing}} if self.provider_routing else {}
        if self.is_website_gateway:
            uuid_mod = globals().get("uuid") or __import__("uuid")
            kwargs["extra_headers"] = {"X-Request-Id": str(uuid_mod.uuid4())}
        attempt = 0
        while True:
            try:
                response = self.client.chat.completions.create(
                    model=self.model,
                    messages=[
                        {"role": "user", "content": prompt}
                    ],
                    **kwargs
                )
                break
            except Exception as e:
                # [checkba] #2274: log each zero-data-retention refusal (model only, no content)
                if getattr(e, 'status_code', None) == 404 and 'data policy' in str(e).lower():
                    logger.warning("Zero-data-retention refusal (no ZDR endpoint available): model=%s (ppt text)", self.model)
                # [checkba] busy (429) was turned away before any work: wait and send it again, a few times
                attempt += 1
                delay = image_policy.busy_delay(attempt) if image_policy.is_busy(e) else None
                if delay is None:
                    raise
                logger.info("Text service busy (429), retry %d in %.0fs: model=%s", attempt, delay, self.model)
                time.sleep(delay)
        content = response.choices[0].message.content if response.choices else ""
        return strip_think_tags(content or "")
