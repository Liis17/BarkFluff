import hashlib
import unittest
from pathlib import Path


class LandingStylesTests(unittest.TestCase):
    def test_pages_request_current_assets(self):
        site = Path(__file__).resolve().parents[2] / 'Backend/Barkfluff.WebServer'
        shared = ['site-landing.css', 'site-landing.js', 'cookie-notice.js']
        legal = ['legal/privacy-policy', 'legal/terms-of-service',
                 'legal/account-deletion', 'legal/encryption']
        pages = {page: shared for page in ['barkfluff', 'about', 'selfhosted', '404', *legal]}
        pages['userpage'] = ['site-landing.css', 'cookie-notice.js']
        pages['UniqueUsers/paws.page'] = ['cookie-notice.js']
        for page, assets in pages.items():
            html = (site / 'html' / f'{page}.html').read_text(encoding='utf-8')
            for asset in assets:
                with self.subTest(page=page, asset=asset):
                    content = (site / 'files' / asset).read_text(encoding='utf-8')
                    version = hashlib.sha256(content.encode()).hexdigest()[:12]
                    url = f'"/assets/{asset}?v={version}"'
                    self.assertTrue(url in html, f'Update asset link to {url}')
