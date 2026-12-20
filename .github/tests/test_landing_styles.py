import hashlib
import unittest
from pathlib import Path


class LandingStylesTests(unittest.TestCase):
    def test_pages_request_current_styles(self):
        site = Path(__file__).resolve().parents[2] / 'Backend/Barkfluff.WebServer'
        css = (site / 'files/site-landing.css').read_text(encoding='utf-8')
        version = hashlib.sha256(css.encode()).hexdigest()[:12]
        href = f'href="/assets/site-landing.css?v={version}"'
        pages = ['barkfluff', 'about', 'selfhosted', 'legal/privacy-policy',
                 'legal/terms-of-service', 'legal/account-deletion', 'legal/encryption']
        for page in pages:
            with self.subTest(page=page):
                html = (site / 'html' / f'{page}.html').read_text(encoding='utf-8')
                self.assertTrue(href in html, f'Update stylesheet link to {href}')
