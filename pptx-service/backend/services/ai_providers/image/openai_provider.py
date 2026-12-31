"""
OpenAI SDK implementation for image generation

Supports multiple resolution parameter formats for different OpenAI-compatible providers:
- Flat style: extra_body.aspect_ratio + extra_body.resolution
- Nested style: extra_body.generationConfig.imageConfig.aspectRatio + imageSize

Note: Not all providers support 2K/4K resolution in OpenAI format.
Some may only return 1K regardless of settings.
Resolution validation is handled at the task_manager level for all providers.
"""
import logging
import base64
import re
import time
from io import BytesIO
from typing import Optional, List
from openai import DefaultHttpxClient, OpenAI
from PIL import Image
from .base import ImageProvider
from . import image_policy
from config import get_config
from utils import safe_fetch

logger = logging.getLogger(__name__)


class OpenAIImageProvider(ImageProvider):
    """
    Image generation using OpenAI SDK (compatible with Gemini via proxy)
    
    Supports multiple resolution parameter formats for different providers.
    Resolution support varies by provider:
    - Some providers support 2K/4K via extra_body parameters
    - Some providers only support 1K regardless of settings
    
    The provider will try multiple parameter formats to maximize compatibility.
    """
    
    supports_reference_fallback = True  # [checkba] generate_image takes reference_required

    def __init__(self, api_key: str, api_base: str = None, model: str = "gemini-3-pro-image-preview",
                 provider_routing: dict = None, openrouter: bool = False, modalities: list = None,
                 no_redirects: bool = False):
        """
        Initialize OpenAI image provider
        
        Args:
            api_key: API key
            api_base: API base URL (e.g., https://aihubmix.com/v1)
            model: Model name to use
            no_redirects: [checkba] refuse redirects (the user's own account); default = SDK behaviour
        """
        self.client = OpenAI(
            api_key=api_key,
            base_url=api_base,
            timeout=get_config().OPENAI_TIMEOUT,  # set timeout from config
            max_retries=0,  # Never automatically repeat a potentially billed image request.
            **({'http_client': DefaultHttpxClient(follow_redirects=False)} if no_redirects else {})
        )
        self.api_base = api_base or ""
        self.is_platform = api_key.startswith("awdai_")
        # [checkba] The main backend says so for a relay in front of OpenRouter; its address depends on the brand.
        self.openrouter = openrouter
        # [checkba] OpenRouter provider routing from the main backend; None = request unchanged.
        self.provider_routing = provider_routing
        # [checkba] zero-retention substitution and output modalities: see image_policy
        self.model = image_policy.resolve_image_model(model, provider_routing)
        if self.model != model:
            logger.warning("Image model %s has no zero-retention endpoint: using %s", model, self.model)
        self.modalities = image_policy.modalities_for(self.model, modalities)
    
    def _encode_image_to_base64(self, image: Image.Image) -> str:
        """
        Encode PIL Image to base64 string
        
        Args:
            image: PIL Image object
            
        Returns:
            Base64 encoded string
        """
        buffered = BytesIO()
        # Convert to RGB if necessary (e.g., RGBA images)
        if image.mode in ('RGBA', 'LA', 'P'):
            image = image.convert('RGB')
        image.save(buffered, format="JPEG", quality=95)
        return base64.b64encode(buffered.getvalue()).decode('utf-8')
    
    def _build_extra_body(self, aspect_ratio: str, resolution: str) -> dict:
        """
        Build extra_body parameters for resolution control.
        
        Uses multiple format strategies to support different providers:
        1. Flat style: aspect_ratio + resolution at top level
        2. Nested style: generationConfig.imageConfig structure
        
        Args:
            aspect_ratio: Image aspect ratio (e.g., "16:9", "9:16")
            resolution: Image resolution ("1K", "2K", "4K")
            
        Returns:
            Dict with extra_body parameters
        """
        # Ensure resolution is uppercase (some providers require "4K" not "4k")
        resolution_upper = resolution.upper()
        # OpenRouter uses image_config, not the legacy proxy generationConfig.
        from urllib.parse import urlparse
        endpoint = urlparse(self.api_base)
        if self.is_platform or self.openrouter or endpoint.hostname == "openrouter.ai":
            return {"image_config": {"aspect_ratio": aspect_ratio, "image_size": resolution_upper}}

        
        # Build comprehensive extra_body that works with multiple providers
        extra_body = {
            # Flat style parameters
            "aspect_ratio": aspect_ratio,
            "resolution": resolution_upper,
            
            # Nested style structure (compatible with some providers)
            "generationConfig": {
                "imageConfig": {
                    "aspectRatio": aspect_ratio,
                    "imageSize": resolution_upper,
                }
            }
        }
        
        return extra_body

    def generate_image(
        self,
        prompt: str,
        ref_images: Optional[List[Image.Image]] = None,
        aspect_ratio: str = "16:9",
        resolution: str = "2K",
        enable_thinking: bool = False,
        thinking_budget: int = 0,
        reference_required: bool = False
    ) -> Optional[Image.Image]:
        """
        Generate image using OpenAI SDK
        
        Supports resolution control via extra_body parameters for compatible providers.
        Note: Not all providers support 2K/4K resolution - some may return 1K regardless.
        Note: enable_thinking and thinking_budget are ignored (OpenAI format doesn't support thinking mode)
        
        The provider will:
        1. Try to use extra_body parameters (API易/AvalAI style) for resolution control
        2. Use system message for aspect_ratio as fallback
        
        Args:
            prompt: The image generation prompt
            ref_images: Optional list of reference images
            aspect_ratio: Image aspect ratio
            resolution: Image resolution ("1K", "2K", "4K") - support depends on provider
            enable_thinking: Ignored, kept for interface compatibility
            thinking_budget: Ignored, kept for interface compatibility
            
        Returns:
            Generated PIL Image object, or None if failed
        """
        try:
            # Build message content
            content = []
            
            # Add reference images first (if any)
            if ref_images:
                for ref_img in ref_images:
                    base64_image = self._encode_image_to_base64(ref_img)
                    content.append({
                        "type": "image_url",
                        "image_url": {
                            "url": f"data:image/jpeg;base64,{base64_image}"
                        }
                    })
            
            # Add text prompt
            content.append({"type": "text", "text": prompt})
            
            logger.debug(f"Calling OpenAI API for image generation with {len(ref_images) if ref_images else 0} reference images...")
            logger.debug(f"Config - aspect_ratio: {aspect_ratio}, resolution: {resolution}")
            
            # Build extra_body with resolution parameters for compatible providers
            extra_body = self._build_extra_body(aspect_ratio, resolution)
            if self.provider_routing:
                extra_body["provider"] = self.provider_routing
            logger.debug(f"Using extra_body for resolution control: {extra_body}")
            
            # Use both system message (for basic providers) and extra_body (for advanced providers)
            attempt = 0
            while True:
                try:
                    response = self.client.chat.completions.create(
                        model=self.model,
                        messages=[
                            {"role": "system", "content": f"aspect_ratio={aspect_ratio}, resolution={resolution}"},
                            {"role": "user", "content": content},
                        ],
                        modalities=self.modalities,
                        extra_body=extra_body
                    )
                    break
                except Exception as e:
                    # [checkba] the model turned the input pictures down: make the slide from the text alone
                    # (style description, plain layout). Never for edits: they need the slide they change.
                    if (image_policy.reference_rejected(e) and not reference_required
                            and any(part.get("type") == "image_url" for part in content)):
                        logger.warning("Image model %s rejected the reference picture(s): retrying without them",
                                       self.model)
                        content = [part for part in content if part.get("type") != "image_url"]
                        continue
                    # [checkba] #2274: log each zero-data-retention refusal (model only, no content)
                    if getattr(e, 'status_code', None) == 404 and 'data policy' in str(e).lower():
                        logger.warning("Zero-data-retention refusal (no ZDR endpoint available): model=%s (ppt image)", self.model)
                    # [checkba] busy (429) was turned away before any work: wait and send it again, a few times
                    attempt += 1
                    delay = image_policy.busy_delay(attempt) if image_policy.is_busy(e) else None
                    if delay is None:
                        raise
                    logger.info("Image service busy (429), retry %d in %.0fs: model=%s", attempt, delay, self.model)
                    time.sleep(delay)
            
            logger.debug("OpenAI API call completed")
            
            # Extract image from response - handle different response formats
            def field(value, key, default=None):
                return value.get(key, default) if isinstance(value, dict) else getattr(value, key, default)

            message = field(field(response, 'choices')[0], 'message')
            from urllib.parse import urlparse
            endpoint = urlparse(self.api_base)
            is_openrouter = self.is_platform or self.openrouter or endpoint.hostname == "openrouter.ai"
            # OpenRouter returns generated images separately from textual content.
            # Only inline data is accepted; model-provided URLs must not trigger requests.
            for part in field(message, 'images', []) or []:
                url = field(field(part, 'image_url', {}), 'url', '')
                if isinstance(url, str) and re.fullmatch(r'data:image/[^;,]+;base64,[A-Za-z0-9+/=\r\n]+', url):
                    image_data = base64.b64decode(url.split(',', 1)[1])
                    image = Image.open(BytesIO(image_data))
                    image.load()
                    return image
            if isinstance(message, dict):
                from types import SimpleNamespace
                message = SimpleNamespace(**message)
            
            # Debug: log available attributes
            logger.debug(f"Response message attributes: {dir(message)}")
            
            # Try multi_mod_content first (custom format from some proxies)
            if hasattr(message, 'multi_mod_content') and message.multi_mod_content:
                parts = message.multi_mod_content
                for part in parts:
                    if "inline_data" in part:
                        image_data = base64.b64decode(part["inline_data"]["data"])
                        image = Image.open(BytesIO(image_data))
                        logger.debug(f"Successfully extracted image: {image.size}, {image.mode}")
                        return image
            
            # Try standard OpenAI content format (list of content parts)
            if hasattr(message, 'content') and message.content:
                # If content is a list (multimodal response)
                if isinstance(message.content, list):
                    for part in message.content:
                        if isinstance(part, dict):
                            # Handle image_url type
                            if part.get('type') == 'image_url':
                                image_url = part.get('image_url', {}).get('url', '')
                                if image_url.startswith('data:image'):
                                    # Extract base64 data from data URL
                                    base64_data = image_url.split(',', 1)[1]
                                    image_data = base64.b64decode(base64_data)
                                    image = Image.open(BytesIO(image_data))
                                    logger.debug(f"Successfully extracted image from content: {image.size}, {image.mode}")
                                    return image
                            # Handle text type
                            elif part.get('type') == 'text':
                                text = part.get('text', '')
                        elif hasattr(part, 'type'):
                            # Handle as object with attributes
                            if part.type == 'image_url':
                                image_url = getattr(part, 'image_url', {})
                                if isinstance(image_url, dict):
                                    url = image_url.get('url', '')
                                else:
                                    url = getattr(image_url, 'url', '')
                                if url.startswith('data:image'):
                                    base64_data = url.split(',', 1)[1]
                                    image_data = base64.b64decode(base64_data)
                                    image = Image.open(BytesIO(image_data))
                                    logger.debug(f"Successfully extracted image from content object: {image.size}, {image.mode}")
                                    return image
                # If content is a string, try to extract image from it
                elif isinstance(message.content, str):
                    content_str = message.content
                    
                    # Try to extract Markdown image URL: ![...](url)
                    markdown_pattern = r'!\[.*?\]\((https?://[^\s\)]+)\)'
                    markdown_matches = re.findall(markdown_pattern, content_str)
                    if markdown_matches and not is_openrouter:
                        image_url = markdown_matches[0]  # Use the first image URL found
                        try:
                            # [checkba] dev-board#2624: the URL comes from the model reply; every hop is address-checked
                            data = safe_fetch.fetch(image_url, max_bytes=safe_fetch.IMAGE_MAX_BYTES, timeout=30)
                            image = Image.open(BytesIO(data))
                            image.load()  # Ensure image is fully loaded
                            logger.debug(f"Successfully downloaded image from Markdown URL: {image.size}, {image.mode}")
                            return image
                        except Exception as download_error:
                            logger.warning(f"Failed to download image from Markdown URL: {download_error}")
                    
                    # Try to extract plain URL (not in Markdown format)
                    url_pattern = r'(https?://[^\s\)\]]+\.(?:png|jpg|jpeg|gif|webp|bmp)(?:\?[^\s\)\]]*)?)'
                    url_matches = re.findall(url_pattern, content_str, re.IGNORECASE)
                    if url_matches and not is_openrouter:
                        image_url = url_matches[0]
                        try:
                            # [checkba] dev-board#2624: the URL comes from the model reply; every hop is address-checked
                            data = safe_fetch.fetch(image_url, max_bytes=safe_fetch.IMAGE_MAX_BYTES, timeout=30)
                            image = Image.open(BytesIO(data))
                            image.load()
                            logger.debug(f"Successfully downloaded image from plain URL: {image.size}, {image.mode}")
                            return image
                        except Exception as download_error:
                            logger.warning(f"Failed to download image from plain URL: {download_error}")
                    
                    # Try to extract base64 data URL from string
                    base64_pattern = r'data:image/[^;]+;base64,([A-Za-z0-9+/=]+)'
                    base64_matches = re.findall(base64_pattern, content_str)
                    if base64_matches:
                        base64_data = base64_matches[0]
                        logger.debug(f"Found base64 image data in string")
                        try:
                            image_data = base64.b64decode(base64_data)
                            image = Image.open(BytesIO(image_data))
                            logger.debug(f"Successfully extracted base64 image from string: {image.size}, {image.mode}")
                            return image
                        except Exception as decode_error:
                            logger.warning(f"Failed to decode base64 image from string: {decode_error}")
            
            # Log raw response for debugging
            logger.warning(f"Unable to extract image. Raw message type: {type(message)}")
            logger.warning(f"Message content type: {type(getattr(message, 'content', None))}")
            
            raise ValueError("No valid multimodal response received from OpenAI API")
            
        except Exception as e:
            error_detail = f"Image generation failed: {type(e).__name__}"
            logger.error(error_detail)
            # [checkba] keep the HTTP status (no message text) so the task can say why pictures are missing
            err = Exception(error_detail)
            err.status_code = getattr(e, 'status_code', None)
            raise err from None
