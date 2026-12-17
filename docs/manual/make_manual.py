"""SyncCamPhone user manual (PDF, ReportLab).

Usage: python docs/manual/annotate.py            (screenshots -> docs/manual/img)
       python docs/manual/make_manual.py         -> English manual
       python docs/manual/make_manual.py de      -> German (lang/de.json); also fr, nl, sl, zh, ja, es, ko, cs
       python docs/manual/make_manual.py all     -> all languages
       python docs/manual/make_manual.py extract -> lang/strings_en.json (all English strings)
Authors: Damir Vrancic and Claude
"""
import json
import sys
from pathlib import Path

from reportlab.graphics.shapes import Drawing, String, Circle
from reportlab.lib import colors
from reportlab.lib.enums import TA_CENTER
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import ParagraphStyle
from reportlab.lib.units import mm
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.platypus import (BaseDocTemplate, Frame, PageTemplate, Paragraph, Spacer, Table, TableStyle,
                                PageBreak, KeepTogether, NextPageTemplate, Image)
from reportlab.platypus.tableofcontents import TableOfContents

HERE = Path(__file__).resolve().parent
IMG = HERE / 'img'
OUT_BASE = 'SyncCamPhone_User_Manual_V0_211'
LANGS = ['de', 'fr', 'nl', 'sl', 'zh', 'ja', 'es', 'ko', 'cs']
SUFFIX = {'sl': 'SI', 'zh': 'CN', 'ja': 'JP', 'cs': 'CZ', 'ko': 'KR'}  # V0.211: file name endings = ISO 3166-1 country codes
TR = {}          # English -> translation of the current language
SEEN = []        # English strings in build order (extract mode)
MISSING = []
CUR = {'lang': 'en'}  # translations are longer: some pictures a bit smaller


def t(s):
    """Translate one text (the exact English string is the key)."""
    if not s:
        return s
    if s not in SEEN:
        SEEN.append(s)
    if not TR:
        return s
    v = TR.get(s)
    if v is None:
        MISSING.append(s)
        return s
    return v
FONTS = Path('C:/Windows/Fonts')
# body fonts per language: Calibri; Chinese (Simplified) Microsoft YaHei, Japanese Yu Gothic (no italic in
# these: the regular face); registered under the same names, so the styles stay unchanged
FONT_FILES = {'en': ('calibri.ttf', 'calibrib.ttf', 'calibrii.ttf'),
              'zh': ('msyh.ttc', 'msyhbd.ttc', 'msyh.ttc'),
              'ja': ('YuGothM.ttc', 'YuGothB.ttc', 'YuGothM.ttc'),
              'ko': ('malgun.ttf', 'malgunbd.ttf', 'malgun.ttf')}
CJK = ('zh', 'ja')


def _patch_cjk_wrap():
    """Chinese / Japanese line breaks (kinsoku), patched at run time (ReportLab itself unchanged):
    ReportLab's list of characters that may not start a line lacks the full-width ，；：！？ etc., and it
    hangs only ONE such character (in "）。" the "。" started the next line), and it may end a line with
    "（" or "“". Here: the list is completed, up to two such characters hang at the line end, and a line
    never ends on an opening bracket or quote - in both line breakers (cjkFragSplit for paragraphs with
    bold parts, dumbSplit for plain ones)."""
    import inspect
    import reportlab.lib.textsplit as ts
    import reportlab.platypus.paragraph as para
    start = ts.ALL_CANNOT_START + u'，；：！？）”’、。」』】ー'
    end = ts.ALL_CANNOT_END + u'（“‘「『【'
    ts.ALL_CANNOT_START = para.ALL_CANNOT_START = start
    rule = """            if not lineBreak:
                n = 0
                while i<nU and U[i] in ALL_CANNOT_START and n<2:
                    extraSpace -= U[i].width
                    i += 1
                    n += 1
                if n==0 and i-1>lineStartPos+1 and U[i-1] in _CANNOT_END:
                    extraSpace += U[i-1].width
                    i -= 1
"""
    ok = 0
    rule_plain = (rule.replace('if not lineBreak:', 'if True:')
                  .replace('U[i].width', 'widths[i]').replace('U[i-1].width', 'widths[i-1]')
                  .replace('U[i]', 'word[i]').replace('U[i-1]', 'word[i-1]').replace('nU', 'nW'))
    for mod, fname, anchor, code in (
            (para, 'cjkFragSplit', '            lines.append(makeCJKParaLine(U[lineStartPos:i],maxWidth,'
                                   'widthUsed,extraSpace,lineBreak,calcBounds))\n', rule),
            (ts, 'dumbSplit', '            lines.append([extraSpace, word[lineStartPos:i].strip()])\n', rule_plain)):
        src = inspect.getsource(getattr(mod, fname))
        if anchor not in src:
            continue
        ns = dict(vars(mod))
        ns['_CANNOT_END'] = end
        ns['ALL_CANNOT_START'] = start
        exec(compile(src.replace(anchor, code + anchor), mod.__file__, 'exec'), ns)
        setattr(mod, fname, ns[fname])
        ok += 1
    # wordSplit (in textsplit) calls dumbSplit through its module globals: patched above
    return ok == 2


CJK_PATCHED = _patch_cjk_wrap()


FONT = {'': 'Body'}                           # current body font family name (F('-B') = its bold)


def F(style=''):
    """Font name of the current language: F() regular, F('-B') bold, F('-I') italic."""
    return FONT[''] + style


def set_fonts(lang):
    """Each font set under its own names (Body, Body_zh, Body_ja): ReportLab keeps the first font
    registered under a name, so re-registering "Body" in one run (make_manual.py all) did not work."""
    files = FONT_FILES.get(lang, FONT_FILES['en'])
    fam = 'Body' if lang not in FONT_FILES or lang == 'en' else 'Body_' + lang
    if fam not in pdfmetrics.getRegisteredFontNames():
        for sfx, f in zip(('', '-B', '-I'), files):
            pdfmetrics.registerFont(TTFont(fam + sfx, str(FONTS / f), subfontIndex=0) if f.endswith('.ttc')
                                    else TTFont(fam + sfx, str(FONTS / f)))
        pdfmetrics.registerFontFamily(fam, normal=fam, bold=fam + '-B', italic=fam + '-I', boldItalic=fam + '-B')
    FONT[''] = fam
    for st in S.values():
        if not hasattr(st, 'baseFont'):
            st.baseFont = st.fontName             # 'Body', 'Body-B' or 'Body-I'
        st.fontName = st.baseFont.replace('Body', fam, 1)
        st.wordWrap = 'CJK' if lang in CJK else None    # Chinese / Japanese: breaks between characters



VERSION = 'Version V0.211 – December 2026'
INK = colors.HexColor('#1F2933')
ACCENT = colors.HexColor('#1F5A96')
MUTED = colors.HexColor('#5F6B7A')
RULE = colors.HexColor('#C9D3DE')
NOTE_BG = colors.HexColor('#EEF3F8')
WARN_BG = colors.HexColor('#FDF1DE')
TEXT_W = 170 * mm

S = {
    'body': ParagraphStyle('body', fontName='Body', fontSize=10.5, leading=14.5, textColor=INK, spaceAfter=6),
    'h1': ParagraphStyle('h1', fontName='Body-B', fontSize=20, leading=24, textColor=ACCENT, spaceAfter=10),
    'h2': ParagraphStyle('h2', fontName='Body-B', fontSize=13.5, leading=17, textColor=ACCENT, spaceBefore=10,
                         spaceAfter=4, keepWithNext=1),
    'small': ParagraphStyle('small', fontName='Body-I', fontSize=9, leading=12, textColor=MUTED, spaceAfter=6),
    'cell': ParagraphStyle('cell', fontName='Body', fontSize=9.5, leading=12.5, textColor=INK),
    'cellb': ParagraphStyle('cellb', fontName='Body-B', fontSize=9.5, leading=12.5, textColor=INK),
    'bullet': ParagraphStyle('bullet', fontName='Body', fontSize=10.5, leading=14.5, textColor=INK,
                             leftIndent=14, bulletIndent=3, spaceAfter=3),
    'step': ParagraphStyle('step', fontName='Body', fontSize=10.5, leading=14.5, textColor=INK,
                           leftIndent=18, bulletIndent=2, spaceAfter=3),
    'title': ParagraphStyle('title', fontName='Body-B', fontSize=34, leading=40, textColor=ACCENT,
                            alignment=TA_CENTER),
    'subtitle': ParagraphStyle('subtitle', fontName='Body', fontSize=15, leading=20, textColor=INK,
                               alignment=TA_CENTER),
    'center': ParagraphStyle('center', fontName='Body', fontSize=11, leading=15, textColor=MUTED,
                             alignment=TA_CENTER),
    'toc1': ParagraphStyle('toc1', fontName='Body', fontSize=11.5, leading=19, textColor=INK, leftIndent=4),
}


# ---------------------------------------------------------------- building blocks
class H1(Paragraph):
    pass


def h1(text):
    return H1(t(text), S['h1'])


def P(text, st='body'):
    return Paragraph(t(text), S[st])


def bullets(items):
    return [Paragraph(t(x), S['bullet'], bulletText='\u2022') for x in items]


def steps(items):
    return [Paragraph(t(x), S['step'], bulletText='%d.' % (i + 1)) for i, x in enumerate(items)]


def box(flowables, bg=NOTE_BG, label=None):
    inner = ([Paragraph('<b>%s</b>' % t(label), S['body'])] if label else []) + flowables
    tb = Table([[inner]], colWidths=[TEXT_W])
    tb.setStyle(TableStyle([('BACKGROUND', (0, 0), (-1, -1), bg), ('LEFTPADDING', (0, 0), (-1, -1), 9),
                           ('RIGHTPADDING', (0, 0), (-1, -1), 9), ('TOPPADDING', (0, 0), (-1, -1), 7),
                           ('BOTTOMPADDING', (0, 0), (-1, -1), 4)]))
    return KeepTogether([Spacer(1, 2 * mm), tb, Spacer(1, 3 * mm)])


def tip(*paras):
    return box([P(x) for x in paras], label='Tip')


def warn(*paras):
    return box([P(x) for x in paras], bg=WARN_BG, label='Important')


def table(rows, widths, head=True, bold_first=True):
    data = [[Paragraph(t(str(c)), S['cellb' if (head and r == 0) or (bold_first and c_i == 0) else 'cell'])
             for c_i, c in enumerate(row)] for r, row in enumerate(rows)]
    tb = Table(data, colWidths=[w * mm for w in widths], repeatRows=1 if head else 0)
    st = [('VALIGN', (0, 0), (-1, -1), 'TOP'), ('LINEBELOW', (0, 0), (-1, -1), 0.4, RULE),
          ('LEFTPADDING', (0, 0), (-1, -1), 5), ('RIGHTPADDING', (0, 0), (-1, -1), 5),
          ('TOPPADDING', (0, 0), (-1, -1), 3.5), ('BOTTOMPADDING', (0, 0), (-1, -1), 3.5)]
    if head:
        st += [('BACKGROUND', (0, 0), (-1, 0), NOTE_BG), ('LINEBELOW', (0, 0), (-1, 0), 0.8, ACCENT)]
    tb.setStyle(TableStyle(st))
    return tb


def img(name, width):
    path = IMG / (name + '.jpg')
    if not path.exists():  # draft: screenshot not taken yet
        return Paragraph('[screenshot %s]' % name, S['center'])
    from PIL import Image as PI
    w, h = PI.open(path).size
    im = Image(str(path), width=width, height=width * h / w)
    im.hAlign = 'CENTER'
    return im


def pic(name, width=TEXT_W, caption=None, head=None):
    im = img(name, width)
    out = ([P(head, 'h2')] if head else []) + [Spacer(1, 1 * mm), im]
    if caption:
        out.append(Spacer(1, 1 * mm))
        out.append(P(caption, 'small'))
    return KeepTogether(out)


def legend(rows):
    return table([['', 'Part', 'What it does']] + rows, [8, 34, 128])


def button_colours():
    d = Drawing(TEXT_W, 70)
    items = [('#2E7D32', '1/1', 'all camera phones in sync'), ('#F9A825', '1/2', 'some in sync'),
             ('#D32F2F', '0/1', 'none in sync')]
    for i, (c, n, txt) in enumerate(items):
        x = 40 + i * 165
        d.add(Circle(x, 38, 25, fillColor=colors.HexColor(c), strokeColor=colors.white, strokeWidth=2.5))
        d.add(String(x, 41, '3D', fontName=F('-B'), fontSize=11, fillColor=colors.white, textAnchor='middle'))
        d.add(String(x, 29, n, fontName=F(), fontSize=9, fillColor=colors.white, textAnchor='middle'))
        d.add(String(x + 33, 35, t(txt), fontName=F(), fontSize=10, fillColor=INK))
    return d


# ---------------------------------------------------------------- page templates
class Doc(BaseDocTemplate):
    def afterFlowable(self, f):
        if isinstance(f, H1):
            self.notify('TOCEntry', (0, f.getPlainText(), self.page))


def on_page(c, doc):
    c.saveState()
    c.setFont(F(), 8.5)
    c.setFillColor(MUTED)
    c.drawString(20 * mm, 12 * mm, t('SyncCamPhone V0.211 \u2013 User Manual'))
    c.drawRightString(190 * mm, 12 * mm, str(doc.page))
    c.setStrokeColor(RULE)
    c.setLineWidth(0.5)
    c.line(20 * mm, 15.5 * mm, 190 * mm, 15.5 * mm)
    c.restoreState()


def on_cover(c, doc):
    c.saveState()
    c.setFillColor(ACCENT)
    c.rect(0, A4[1] - 18 * mm, A4[0], 18 * mm, stroke=0, fill=1)
    c.rect(0, 0, A4[0], 10 * mm, stroke=0, fill=1)
    c.restoreState()


# ---------------------------------------------------------------- content
def cover():
    return [Spacer(1, 50 * mm), P('SyncCamPhone', 'title'), Spacer(1, 6 * mm),
            P('Synchronised stereo photos and videos with Android phones', 'subtitle'), Spacer(1, 4 * mm),
            P('User Manual', 'subtitle'), Spacer(1, 12 * mm),
            pic('master_photo', width=150 * mm), Spacer(1, 30 * mm),
            P('For Google Pixel 7a, Pixel 10 Pro, Pixel 4 and Xreal Beam Pro', 'center'), P(VERSION, 'center'), Spacer(1, 4 * mm),
            P('Damir Vrancic and Claude', 'center'), NextPageTemplate('page'), PageBreak()]


def contents():
    toc = TableOfContents()
    toc.levelStyles = [S['toc1']]
    toc.dotsMinLevel = 0
    return [P('Contents', 'h1'), toc, PageBreak()]


def ch_intro():
    return [
        h1('1. Introduction'),
        P('SyncCamPhone turns two (or more) Android phones into one stereo camera. One phone is the '
          '<b>CONTROL</b> phone: you operate everything from it. The other phones are <b>camera phones</b>: they '
          'follow the CONTROL phone. All phones take each photo, and record each video frame, at the same moment. '
          'The left and right images can then be combined into a 3D photo or video using stereo software such as '
          'StereoMate (https://github.com/crunchy3d/StereoMate), or StereoPhoto Maker and StereoMovie Maker. The '
          'most common setup for stereo photography is one phone as <b>CONTROL + CAMERA</b> and the other phone as '
          '<b>CAMERA</b> only.'),
        P('How does it work? Every phone has its own clock, and no two clocks run exactly alike. The phones '
          'therefore keep sending short messages to each other over Wi-Fi and measure how long they take. From '
          'this, each camera phone knows at any moment how far its clock is from the clock of the CONTROL phone, '
          'so all phones share one common time. For video, every camera keeps its frames in sync with the others: '
          'each frame starts at the same moment on all phones, like with professional genlocked cameras. For '
          'photos, every phone uses the camera frame closest to the same moment.'),
        P('The <b>SYNC ±N µs</b> shown on the screen is the app\'s own estimate, including its uncertainty. '
          'Measured with a fast LED, the real difference between two phones of the same model is usually about '
          '0.2–0.35 ms, because the Wi-Fi messages do not take exactly the same time in both directions. With '
          'this asymmetry measured and entered (SYSTEM → LED test), about ±0.05 ms was reached. Both are far '
          'below the duration of one video frame (33 ms).'),
        pic('setup_10pro', width=150 * mm, caption='Two Pixel 10 Pro on a stereo bar (left: CONTROL + CAMERA, '
                                                    'right: CAMERA). The CONTROL phone shows the estimated '
                                                    'synchronisation including its uncertainty (SYNC ±26 µs), the '
                                                    'CAMERA phone the estimate without the uncertainty under Phase '
                                                    '(−1 µs). The green line is the leveller (chapter 7.4).'),
        P('What the app can do', 'h2'),
        *bullets(['<b>Stereo photos</b>: <b>JPEG</b>, optionally with the camera\'s raw <b>DNG</b>, with the same '
                  'exposure, white balance and focus on all phones.',
                  '<b>HDR+</b>: 3 to 15 frames of the same exposure, taken around the moment of the press and '
                  'merged in the phone into one photo with less noise and more detail in the bright and dark '
                  'parts. In low light (on a tripod, or handheld on phones with lens stabilisation) a few '
                  'longer frames are added for the shadows. Moving objects are taken from one frame, so they '
                  'stay sharp.',
                  '<b>Astro</b>: a series of long exposures (up to 16 s per frame) on a tripod for night skies '
                  'and night landscapes.',
                  '<b>Self-timer</b> and <b>time-lapse</b>: synchronised stereo photos after a countdown or at a '
                  'fixed interval.',
                  '<b>Leveller</b>: a horizon line and the tilt of every phone on its screen.',
                  '<b>Stereo video</b> up to 4K at 30 frames per second, with sound.',
                  '<b>Lenses</b>: main, ultra-wide, telephoto and front camera, and on the Xreal Beam Pro both main lenses '
                  '(left or right separately), selected on the CONTROL phone. Some lenses are not available on '
                  'certain phone models outside Video or JPEG mode.',
                  '<b>Shutter buttons</b>: a Bluetooth selfie remote, the phone\'s volume buttons or a USB shutter '
                  '(on some headphones) can also release the shutter on all phones.',
                  '<b>MONO</b>: the same photo and video modes on a single phone.',
                  '<b>Backup</b>: settings and calibrations saved as files and loaded back, e.g. after a new '
                  'installation.',
                  '<b>Remote trigger</b> (experimental, not in RE_SyncCamPhone): presses the shutter of Google '
                  'Camera or the record button of Blackmagic Camera on all phones at the same moment.']),
        P('What you need', 'h2'),
        *bullets(['Two phones of the same model, e.g. a pair of <b>Google Pixel 7a</b>, <b>Pixel 8 Pro</b>, '
                  '<b>Pixel 10 Pro</b>, <b>Pixel 4</b> or <b>Xreal Beam Pro</b> (left or right lens). If you use '
                  'different models, reliable synchronisation is not guaranteed and the real sync can differ from '
                  'what is shown on the screen, so manual corrections in the settings are required. Other phones: '
                  'the app finds their lenses by itself; <b>Probe → Timing test</b> shows whether a phone can be '
                  'synchronised.',
                  '<b>Android 10</b> or newer on every phone.',
                  'A stereo bar or rig that holds both phones side by side, in landscape, at the same height. '
                  'Because phones are thin, they can also overlap on the bar in some situations, although this is '
                  'generally not recommended.',
                  'For Astro and time-lapse: a stable tripod.',
                  'Wi-Fi: the CONTROL or a CAMERA phone creates a hotspot (with its Wi-Fi switched off) and the other '
                  'phone(s) connect to it. No internet '
                  'connection is needed. Alternatively, you can use the same Wi-Fi network in a house.']),
        tip('Use the same app version on all phones (shown on the start screen). The best stereo pairs come from '
            'two phones of the same model. Different models can also be combined and synchronised '
            '(tested: Pixel 4 with Xreal Beam Pro), but their lenses differ, and the brightness of the two pictures '
            'can differ considerably: the sensors are not equally sensitive at the same exposure and ISO.'),
    ]


def ch_start():
    roles = [['Role', 'Use it for'],
             ['CONTROL + CAMERA', 'The phone you operate. It also takes the pictures of its own side. The usual '
                                  'choice for one phone of a stereo pair.'],
             ['CAMERA', 'The other phone(s). They follow the CONTROL phone; you do not need to touch them.'],
             ['CONTROL only', 'Operates the cameras without taking pictures itself (e.g. using a third phone as '
                              'a remote control). Note that it does not display any image on the screen.'],
             ['MONO camera', 'One phone alone, without stereo. Files go to the Mono folder.'],
             ['Probe (camera tests)', 'Technical camera tests (e.g. the timing test for a new phone model).']]
    return [
        h1('2. Installation and first start'),
        P('Installing', 'h2'),
        P('The app is installed by opening the APK file on the phone (allow "install unknown apps"), or from a PC '
          'with USB debugging (developer options) using a suitable program, like '
          'https://github.com/crunchy3d/webusb-apk-installer. Start <b>SyncCamPhone</b> on every phone and allow the camera, '
          'microphone and photos permissions when Android asks. An update installs over the old version and keeps '
          'all settings and permissions. Test versions up to V0.101 (CamSyncProbe) are a separate app: '
          'uninstall them.'),
        P('SyncCamPhone needs <b>Android 10</b> or newer. On older phones Android refuses the installation '
          '("not compatible").'),
        P('Two versions', 'h2'),
        table([['App', 'What it is'],
               ['SyncCamPhone', 'The full version, with everything described in this manual.'],
               ['RE_SyncCamPhone', 'A restricted version for app stores with stricter rules: no remote trigger '
                                   '(chapter 8) and no permission to read photos and videos (the file numbers: '
                                   'chapter 9). Everything else is the same.']], [42, 128]),
        P('Both can be installed on the same phone, but only one may be open at a time. Use the same version on '
          'all phones of a pair.'),
        P('Connecting the phones', 'h2'),
        *steps(['On the <b>CONTROL</b> (or <b>CONTROL + CAMERA</b>) phone, turn off Wi-Fi and turn on the Wi-Fi hotspot '
                'in the Android settings.',
                'On each <b>CAMERA</b> phone, connect to that hotspot. Note that internet access is not required on '
                'either phone.',
                'Start SyncCamPhone on all phones and choose the role (below).']),
        warn('All phones must be on the <b>same</b> Wi-Fi network. A camera phone on another network keeps '
             'switching its camera on and off (the picture flickers). Do not run a second CONTROL phone on the '
             'same network.'),
        tip('The hotspot can be opened on any phone of the pair, the CONTROL or a CAMERA phone (with its Wi-Fi '
            'switched off); it uses almost no extra battery. A house Wi-Fi also works, but a hotspot of one of the phones gives the most stable '
            'clock sync. If a third device opens the hotspot, all messages pass through it and the sync gets less '
            'precise.'),
        pic('start_screen', head='The start screen', width=105 * mm,
            caption='The start screen shows the version and the lenses this phone has. It turns with the phone. In '
                    'landscape, CAMERA is at the right edge: it stays usable when the other phone covers most of '
                    'this screen (overlapping phones on a stereo bar).'),
        table(roles, [42, 128]),
        Spacer(1, 3 * mm),
        # V0.109: the question is as wide as the screen in landscape -> picture above the text
        KeepTogether([img('position_dialog', 120 * mm), Spacer(1, 1 * mm),
                      P('The second screen: selection of the camera position.', 'small'), Spacer(1, 3 * mm),
                      P('After <b>CONTROL + CAMERA</b> or <b>CAMERA</b> the app asks for the <b>position of this '
                        'camera</b>: <b>LEFT</b> or <b>RIGHT</b>. Seen from behind the phones, the left phone writes '
                        'files ending in <b>-l</b>, the right phone files ending in <b>-r</b>. Stereo software pairs '
                        'the files by these endings.')]),
        P('The two buttons stand side by side like the phones: <b>LEFT</b> on the left, <b>RIGHT</b> on '
          'the right. In landscape mode, the question spans the width of the screen, so RIGHT is on the right '
          'half. Therefore, it can also be selected on the right phone when its screen is partly covered by the '
          'left phone (overlapping phones).'),
        P('If two phones choose the same side, a <b>red note</b> on the CONTROL phone and on those '
          'cameras names them for a few seconds ("Both RIGHT: … the file names will not pair"). It '
          'is only a warning: a third camera may share a side on purpose.'),
        P('Once the roles are chosen, the cameras start by themselves. Wait until the status at the top left '
          'turns green (<b>SYNC</b>, see chapter 3). The first time a pair is used this takes about 20–40 s. '
          'Each camera phone remembers how fast its clock runs compared with that CONTROL phone, so later starts '
          'of the same pair are green within a few seconds, also when the two phones swap roles.'),
    ]


def ch_main():
    master_rows = [
        ['1', 'Sync status', '<b>Green SYNC ±N µs</b>: all camera phones are connected and their clocks '
                             'agree within N microseconds. <b>Yellow</b>: in sync, frames still being aligned, or <b>(measuring)</b> '
                             'for a few seconds after a correction (the last value is shown). '
                             '<b>Red SYNC …</b>: a camera phone is missing or not in sync yet. Then each camera '
                             'phone with its side (L / R).'],
        ['2', 'Standby (moon)', 'Switches all cameras off to save battery. Tap the CONTROL screen to wake them.'],
        ['3', 'Photo chip', 'Aspect ratio, size and format (e.g. 16:9, 12 MP, HDR+). Tap it to open the photo '
                            'settings.'],
        ['4', 'Lens', 'The lens (1× main, 0.5× ultra-wide, Front). Tap for the next lens (chapter 4).'],
        ['5', 'Exposure', 'Shutter time. Tap for a slider.'],
        ['6', 'ISO', 'Sensitivity. Tap for a slider.'],
        ['7', 'WB', 'White balance (here: shared and locked). Tap for a slider in Kelvin.'],
        ['8', 'Focus', 'Focus distance. Tap for a slider (or auto).'],
        ['9', 'AE', 'Measures the light and sets the same exposure on all phones, then shows the brightness '
                    'panel. Long press: only the panel (chapter 5.8).'],
        ['10', 'Image', 'The whole camera picture. Parts outside the chosen aspect ratio are darkened. '
                        'Tap a point to focus there.'],
        ['11', 'VIDEO / PHOTO', 'Switches between video and photo mode.'],
        ['12', 'Shutter', 'Takes a photo on all phones (<b>PHOTO #N</b> shows the number of the next photo). '
                          'In video mode it starts and stops the recording.'],
        ['13', 'Settings', 'Opens the settings (chapter 7).'],
        ['14', 'Leveller', 'The line that stays on the real horizon (green within 0.5°), the level and the '
                           'pitch (↕) of this phone; at the bottom (yellow) the left - right differences '
                           '(chapter 7.4).'],
    ]
    cam_rows = [
        ['1', 'Sync status', 'As on the CONTROL phone: <b>aligned</b> means the camera frames are in sync.'],
        ['2', 'Chips', 'Mode, frame rate, exposure, white balance and focus received from the CONTROL phone.'],
        ['3', 'Lens', 'This camera\'s lens. Tap it to choose another lens for this phone only (chapter 4).'],
        ['4', 'Information', '<b>Battery</b>, <b>Free</b> memory, <b>≈ min video</b> that still fits, '
                             '<b>Phase</b> (estimated frame timing error without the uncertainty = the measured '
                             'sync), <b>Clock</b> (estimated clock difference), <b>RTT</b> (Wi-Fi round-trip '
                             'time).'],
        ['5', 'Settings', 'The camera phone is <b>controlled by CONTROL</b>. Its own settings hold only the '
                          'values of this phone (Timestamp offset, Sound offset, Level and Pitch offset), '
                          'information, and the backup of its calibrations (chapter 7.5).'],
    ]
    return [
        h1('3. The main screen'),
        P('Hold the phones in landscape. Everything is operated from the CONTROL phone; the camera phones show '
          'their own picture and status.'),
        pic('master_photo', head='3.1 CONTROL phone', width=TEXT_W if CUR['lang'] == 'en' else 130 * mm, caption='CONTROL phone in photo mode.'),
        legend(master_rows),
        PageBreak(),
        pic('camera_photo', head='3.2 Camera phone', width=140 * mm if CUR['lang'] == 'en' else 110 * mm, caption='Camera phone (follows the CONTROL phone).'),
        legend(cam_rows),
        P('3.3 Sliders', 'h2'),
        P('Tap the exposure (AE), ISO, white balance or focus chip to get a slider. The new value goes to all phones '
          'when you lift the finger. Exposure and ISO change without restarting the cameras, so the sync stays '
          'green. White balance and focus sliders also have an <b>auto</b> button. The Back key closes the '
          'slider without a change.'),
        pic('master_slider', width=95 * mm if CUR['lang'] == 'en' else 75 * mm, caption='Exposure slider (video mode).'),
        P('3.4 Standby', 'h2'),
        P('After a time without use (120 s by default, see SYSTEM settings) or with the moon button, all cameras '
          'switch off. The CONTROL phone shows <b>tap to wake</b>, the camera phones <b>tap the CONTROL phone to '
          'wake</b>. After waking, the exposure is measured again automatically.'),
        warn('Keep SyncCamPhone in front on the CONTROL phone. If its screen goes off or another app is opened, '
             'it stops answering; the cameras reconnect when it is back, and the clock needs about 30 s to '
             'settle again.'),
        P('3.5 Viewing photos and videos', 'h2'),
        *bullets(['Tap the thumbnail under the shutter: the last photo or video opens full screen. Swipe right for '
                  'older and left for newer ones (the files of this phone only).',
                  'Photos: pinch to zoom, drag to move, double tap for fit / 100 %. When zoomed in, a swipe moves '
                  'within the photo.',
                  'Videos: tap to play or pause (with sound); the bar at the bottom jumps to any point.',
                  'The X or the Back key closes the viewer.']),
    ]


def ch_lenses():
    rows = [['Lens', 'Formats', 'Remarks'],
            ['Main 1×', 'all', 'Default; the app always starts with the main lens.'],
            ['Ultra-wide 0.5×', 'all', 'In HDR+, Astro and DNG the ultra-wide uses its own sensor\'s raw image, '
                                       'and its distortion is corrected like in the camera\'s own JPEG. If a phone '
                                       'still sends the main sensor\'s pictures in some mode, the app notices it '
                                       'within a second, uses Main and shows a red note ("… not available … on this '
                                       'phone - Main used").'],
            ['Front', 'all', 'Longest exposure 1 s (Astro uses 1 s frames).'],
            ['Telephoto', 'all', 'Offered automatically on phones that have one (Pixel 4: 2×, Pixel 10 Pro: 5×). '
                                 'In HDR+, Astro and DNG it uses its own sensor\'s raw image (the real 5× detail '
                                 'on the Pixel 10 Pro). Very close or dark subjects: the phone itself may use the '
                                 'main sensor (a yellow note says so; press AE to try the telephoto again).'],
            ['Left 1× / Right 1×', 'all', 'Xreal Beam Pro only: its two main lenses (chips L 1× and R 1×). Left '
                                          'and Right count as the same lens: no "Different lens" note.']]
    return [
        h1('4. Lenses'),
        P('The app finds the lenses of each phone by itself and lists them on the start screen. Only lenses that '
          'can be synchronised are offered.'),
        *bullets(['<b>CONTROL phone</b>: Settings → PHOTO → <b>Lens</b>, or tap the lens chip (1×) to step '
                  'through the lenses. The choice is copied to all camera phones.',
                  '<b>Camera phone</b>: tap its own <b>Lens</b> chip to use another lens on this phone only, e.g. a '
                  'synchronised main + ultra-wide pair of the same scene. The next lens change on the CONTROL '
                  'phone sets all phones to its lens again.',
                  'When a camera\'s lens still differs from the CONTROL phone\'s 3 s after a lens change, a '
                  '<b>red note</b> shows it for a few seconds on both phones.',
                  'If you never use the selfie lens: SYSTEM → <b>Front lens: hidden</b>. The lens chips then step '
                  'only through the rear lenses, on all phones.']),
        table(rows, [30, 18, 122]),
        tip('For 3D pictures, both phones must use the same lens. The exception is the Xreal Beam Pro, where the '
            'left and right lenses can be used interchangeably (for example, to get three different stereo '
            'bases). Different lenses are useful for non-3D work, for example to capture a wide overview and a '
            'main-lens detail at the same moment.',
            'On some lenses other than the main one, the preview can appear narrower than the final image. The app '
            'always uses the full sensor width, but the preview shows the view provided by the Android system.'),
    ]


def ch_photo():
    fmt = [['Format', 'What you get'],
           ['JPEG', 'One photo from each phone, processed by the camera itself (chapter 5.3). With <b>Save DNG</b> '
                    'also the camera\'s raw DNG of the same frame.'],
           ['HDR+', '3 to 15 frames of the same exposure, taken around the moment of the press and merged in the '
                    'phone into one JPEG: less noise, more detail in the bright and dark parts (chapter 5.4). With '
                    '<b>Save DNG</b> also the merged compressed 16-bit DNG (about 10–15 MB) for editing later.'],
           ['Astro', 'A series of long exposures on a tripod (chapter 5.5). With <b>Save DNG</b> also the merged '
                     'compressed 16-bit DNG.']]
    return [
        h1('5. Taking photos'),
        P('5.1 Basic steps', 'h2'),
        *steps(['Mount the phones on the stereo bar and switch to <b>PHOTO</b>.',
                'Wait for the green <b>SYNC</b>.',
                'Tap <b>AE</b> to measure the light (or set exposure and ISO with the sliders).',
                'Tap the image to focus (recommended before every photo), or set the focus using the focus chip. Note that the displayed distance '
                'does not always correspond to the actual distance, even when the image is in focus. With a '
                'CONTROL only phone, tap the image on a camera phone: all phones then use that distance.',
                'Press the shutter (or a Bluetooth remote, chapter 7.4). All phones take the photo at the same '
                'moment.']),
        P('If the phones are not in sync at the moment of the press (e.g. right after a mode change), the CONTROL '
          'phone shows <b>waiting for sync …</b> and takes the photo as soon as all phones are in sync again '
          '(<b>in sync after 1.2 s</b>). If that does not happen within 8 s, no photo is taken (<b>Not in sync - '
          'photo not taken</b>): the app never saves a pair that is not synchronised.'),
        P('The next photo can be taken when every phone has saved the previous one (JPEG about 2 s, HDR+ several '
          'seconds). A press before that shows <b>Still saving the previous photo - wait a moment</b> and takes no '
          'photo, so that the left and right files always come in pairs. The DNG is saved after the JPEG, so the '
          'JPEG can be seen first.'),
        P('Below the sync status the CONTROL phone shows the result of the last photo, e.g. <b>photo #12: -3 µs'
          '</b> (how far apart the frames of the phones were). The thumbnail under the shutter shows the last photo '
          'or video; tap it to view your photos and videos (chapter 3.5).'),
        P('<b>Self-timer</b> (Settings → PHOTO, <b>Self-timer s</b>, 0 = off): the shutter starts a countdown '
          'shown on all phones, with beeps at 3, 2, 1; then the photo is taken. Press the shutter again to '
          'cancel. Useful on a tripod, so that touching the phone does not shake the photo.'),
        P('5.2 Formats', 'h2'),
        P('Choose the format in <b>Settings → PHOTO → Format</b> (or tap the photo chip). A JPEG is always saved; '
          '<b>Save DNG</b> (default off) adds a DNG for your own processing.'),
        table(fmt, [30, 140]),
        P('5.3 JPEG: exposure limits', 'h2'),
        P('A JPEG is a single frame, processed by the camera itself (natural skin and detail). Two settings in '
          '<b>Settings → PHOTO</b> (shown only for JPEG) are the limits of AE: it first makes the shutter longer '
          '(at ISO 50) up to the <b>Slowest shutter</b> (default <b>1/31 s</b>), then raises the ISO up to the '
          '<b>Max ISO</b> (default <b>400</b>).'),
        *bullets(['For people who talk or move, 1/60 s or 1/125 s keeps them sharper.',
                  'Slower than 1/31 s (1/15 s to 1/4 s): all phones switch to longer frames. Use a tripod, or keep the phone steady if it '
                  'has optical stabilisation; the '
                  'phones need a few seconds to synchronise again, and the CONTROL phone shows <b>Hold still</b> '
                  'with the exposure time when you press the shutter.',
                  'When the light is too low at these limits, the photo gets darker: AE shows a yellow note (e.g. '
                  '<b>Not enough light −1.3 EV: use HDR+</b>) and the exposure chip shows <b>-1.3 EV</b>. Use HDR+, '
                  'or brighten the picture with the brightness slider that opens after AE, or with the ISO slider: '
                  'both may go beyond the limits, up to ISO 3200 (the next AE returns to the limits).']),
        P('5.4 HDR+', 'h2'),
        P('HDR+ takes several frames of the <b>same</b> exposure from the moment around the press and merges them: '
          'the noise is averaged away, and the bright parts keep their detail because every frame is exposed for '
          'them. The darker the scene, the more frames are used (3 to <b>Max frames</b>, default and at most 15). '
          'Hold the phones still for about a second (or longer in low-light scenes). Moving parts (a talking mouth, hands, people walking) are '
          'taken from one frame only, so they stay sharp. The merging takes a few seconds; both phones develop '
          'their photo at the same time, on the graphics chip.'),
        P('<b>Exposure program</b> (Settings → PHOTO, shown only for HDR+): AE, when light fades, first makes the shutter '
          'longer (at '
          'ISO 50) up to the <b>Indoor shutter</b> (default <b>1/31 s</b>), then raises the ISO up to the '
          '<b>Indoor ISO</b> (default <b>400</b>). In less light the shutter and the ISO rise together up to the '
          '<b>Night shutter</b> (default <b>1/4 s</b>) and the <b>Night ISO</b> (default <b>800</b>). Night shutter '
          '1/31 s = never slower than 1/31 s.'),
        P('<b>Long frames</b>: when the shadows need more light, a few longer frames are added to the normal ones. '
          'On a tripod they can be up to 1 s long; handheld, the app measures the shake with the gyroscope and '
          'selects frames that remain sharp (on phones with lens stabilisation, see <b>OIS factor</b>, chapter 7.4), '
          'at most using the Night shutter. The live picture is then slower for a moment, and the phones need a few '
          'seconds to synchronise again. Long frames need the <b>Long-frame test</b> on every phone, once '
          '(chapter 7.4); without it, HDR+ uses only normal frames.'),
        P('At night the live picture is shown brighter than the camera frames (up to 64×, only on the screen) so '
          'that you can frame and focus. The photos are not changed by this.'),
        tip('In very dark scenes use a tripod or lean the phones against something steady. For fast movement use '
            'JPEG with a shorter Slowest shutter.'),
        pic('master_astro', head='5.5 Astro (tripod)',
            caption='Astro selected: the photo chip shows Astro (1), the exposure chip the planned frames (2), '
                    'the shutter ASTRO #N in yellow (3).'),
        *steps(['Put the phones on a <b>tripod</b>. They must not move during the whole series.',
                'Select <b>Format → Astro</b>. The live picture is bright enough to frame and focus (<b>Astro '
                'preview</b>). Tap the image to focus, then tap <b>AE</b>. The chips show the planned exposures.',
                'Press the shutter (<b>ASTRO #N</b>). The series starts on all phones at the same moment, a few '
                'seconds later, so that touching the phone does not shake the first frame. The phones start '
                'within about 1 ms of each other.',
                'Do not touch the phones until the series has ended (<b>Duration</b> 1 or 2 minutes). During the '
                'series, the shutter shows <b>STOP ASTRO</b>: press it to cancel. It also shows the number of '
                'remaining seconds at the top.',
                'The phones merge the frames (some seconds) and save the photo.']),
        P('The final picture is made from the longest frames, like a real long exposure: moving lights (cars, '
          'planes) leave trails. Shorter <b>light frames</b> keep the lamps from burning out; <b>Light frame '
          'steps</b> sets how many there are (1.5 EV: more frames, smoother glows). <b>Light colour</b> decides '
          'how overexposed lights and car trails look: <b>White</b> = white cores, <b>Soft</b> (default) and '
          '<b>Full</b> = the colour of their glow. <b>Astro WB</b> sets the colour of the night sky, '
          '<b>Brightness</b> natural or bright. Astro sharpening is adaptive: no dark rings around stars and '
          'lights. A series has at most 16 frames.'),
        warn('Astro is never remembered: when the app is started again, the format returns to HDR+. This prevents '
             'starting a long series by mistake.'),
        P('5.6 Time-lapse', 'h2'),
        P('Settings → PHOTO → <b>Time-lapse</b>: <b>On</b>, choose the <b>interval</b> in seconds and the number of '
          '<b>frames</b> (0 = until stopped). The shutter then shows <b>TIME-LAPSE</b> (blue); press it to start, '
          'during the series it shows <b>STOP n/N</b>. With the self-timer, the countdown comes only before the '
          'first shot.'),
        *bullets(['Every shot is a normal synchronised photo in the chosen format (not Astro).',
                  'Focus and white balance are locked at the start on all phones.',
                  '<b>Time-lapse AE</b>: <b>locked at start</b> keeps the shutter and the ISO of the start for the '
                  'whole series. <b>each shot (smoothed)</b> measures about 3 s before every photo and changes the '
                  'exposure by at most 1/3 EV per shot (e.g. a sunrise without flicker). <b>keep shutter</b> works '
                  'like each shot, but the shutter of the start stays (the same motion blur in every frame) and '
                  'only the ISO follows the light; only at the ISO limits does the shutter change.',
                  'Each series goes into its own folder <b>Timelapse_NNNN</b> (NNNN = number of its first photo) on '
                  'every phone. No standby during a series.']),
        tip('Choose an interval longer than one shot takes: JPEG about 3 s or more, JPEG + DNG 4 s or more, HDR+ 10 s or '
            'more. If '
            'the interval is shorter, each shot waits until all phones have saved the previous one (a message '
            'says so once per series): no shot is lost and the series stays on its interval grid, it just takes '
            'longer.'),
        P('5.7 MONO', 'h2'),
        P('Choose <b>MONO camera</b> on the start screen to use all photo and video modes on one phone. The status '
          'shows <b>● MONO</b>; files are saved in the <b>Mono</b> folder.'),
        P('5.8 Exposure (AE) and the brightness panel', 'h2'),
        P('The AE chip measures the scene once and gives all phones the same exposure. It does not keep changing '
          'it, so both pictures of a pair always match. Measure again before taking an image, and always when '
          'the light changes.'),
        pic('ae_panel', width=120 * mm,
            caption='Brightness panel: after pressing AE, or with a long press on AE (photo and video).'),
        *bullets(['<b>Reference brightness</b>: moves the measured exposure from -3 to +3 EV (above the maximum '
                  'shutter interval, ISO is raised instead).',
                  '<b>Shutter</b> / <b>Clipped %</b>: chooses what the slider changes. <b>Clipped %</b> sets '
                  'how much of the picture may be overexposed (0 to 10 %) and measures again. Small values protect '
                  'bright parts (a lamp in the picture makes the rest darker); larger values give a brighter '
                  'picture where small lights may burn out.',
                  'The Reference brightness panel appears only when you press AE, not after the automatic measurement at the start or '
                  'after standby.'])]


def ch_video():
    return [
        h1('6. Video'),
        pic('master_video', width=TEXT_W if CUR['lang'] == 'en' else 135 * mm, caption='CONTROL phone in video mode.'),
        legend([['1', 'VIDEO / PHOTO', 'Video mode selected.'],
                ['2', 'Video chip', 'Resolution, frame rate (29.8 → 30 fps: see below) and bit rate. Tap '
                                    'it to open the video settings.'],
                ['3', 'REC', 'Starts the recording on all phones; press again to stop. The top bar shows '
                             '<b>● REC</b> and the recording time.']]),
        P('<b>The phones record at 29.8 frames per second: slightly below 30, so that the app can keep the '
          'frames of all phones in sync.</b> With <b>Conform to 30 fps</b> (default on) the file is marked as 30 fps; it '
          'plays 0.7 % faster, which is not noticeable. Both files have exactly the same frames, so they can be '
          'put side by side without searching for the start.'),
        P('<b>Bitrate mode</b> (VIDEO settings): <b>VBR</b> is an average target - the encoder uses less in easy '
          'scenes and may use more in noisy ones. <b>CBR</b> holds the set bitrate (most detail in busy scenes, '
          'largest files). Each video\'s frame list records the mode used.'),
        P('<b>Lost frames</b>: on some phones (e.g. Xreal Beam Pro at 4K) the camera now and then skips a frame. '
          'A note after the recording says where (e.g. <b>1 frame missing at 0:16.8</b>); the frame list in the '
          'Info folder has the details. With <b>Fill lost frames</b> on, the previous frame is repeated instead, so '
          'both eyes always have the same number of frames (a frame that arrives late is then replaced by the '
          'copy). Using a smaller <b>Preview</b> resolution (VIDEO settings) reduces the load on the camera and '
          'makes dropped frames less frequent.'),
        P('Sound is recorded on every phone. The <b>Sound offset</b> corrects the delay of the phone\'s audio. It '
          'belongs to each phone: on the CONTROL phone in the VIDEO tab, on a camera phone in its own settings '
          '(gear). Empty = <b>auto</b>, the value estimated for this phone model (the field shows it, e.g. auto '
          '(-85)). A typed value is kept on that phone only, also after a restart; a message reminds you to set '
          'the same value on the other phones of the same model.'),
        tip('4K at 80 Mbit/s uses about 600 MB per minute. The camera phone shows how many minutes still fit '
            '(≈ min video).'),
    ]


def ch_settings():
    out = [h1('7. Settings'),
           P('Tap the gear on the CONTROL phone. The settings have four tabs. All values go to every phone; you '
             'never need to change anything on the camera phones, except the few values marked <b>this phone '
             'only</b>. A tap beside the panel or the X at the top right closes it. When you edit a number, the '
             'panel moves the field just above the keyboard. Each setting has a short explanation under it in the '
             'app; rows that belong to one format are shown only when that format is selected.')]
    out += [pic('set_photo', head='7.1 PHOTO', width=110 * mm),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['Lens', '<b>Main 1×</b>, Ultra-wide 0.5×, Telephoto, Front', 'Chapter 4.'],
                   ['Aspect', '4:3, 3:2, <b>16:9</b>, 1:1', 'Shape of the photo (a crop of the 4:3 sensor).'],
                   ['Format', '<b>JPEG</b>, HDR+, Astro', 'Chapter 5.2.'],
                   ['Self-timer s', '<b>0</b> (off)', 'Countdown before the photo (chapter 5.1). The same value '
                                                       'as in VIDEO.'],
                   ['Save DNG', '<b>off</b>, on', 'Also a DNG: JPEG + the camera\'s raw frame; HDR+ / Astro + '
                                                  'the merged compressed 16-bit DNG (about 10–15 MB).']],
                  [34, 52, 84])]
    out += [pic('set_photo_jpeg', head='JPEG', width=110 * mm,
                caption='JPEG selected: Slowest shutter and Max ISO, then the rows for all formats.'),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['Slowest shutter', '1/125, 1/60, <b>1/31</b>, 1/15, 1/8, 1/4 s', 'AE limit (chapter 5.3). '
                                                                                   'Slower than 1/31 s: use a tripod or very steady hands on phones with OIS.'],
                   ['Max ISO', '<b>400</b>', 'AE limit; the sliders go up to 3200.']],
                  [34, 52, 84])]
    out += [PageBreak(), pic('set_photo_hdr', head='HDR+', width=110 * mm),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['Indoor shutter', '1/125, 1/60, <b>1/31 s</b>', 'Chapter 5.4: the shutter rises first up to '
                                                                    'this time …'],
                   ['Indoor ISO', '<b>400</b>', '… then the ISO up to this value.'],
                   ['Night shutter', '1/31, 1/15, 1/8, <b>1/4</b>, 1/3 s', 'In less light shutter and ISO rise '
                                                                          'together up to these limits. 1/31 s = '
                                                                          'never slower.'],
                   ['Night ISO', '<b>800</b>', ''],
                   ['Max frames', '<b>15</b> (3 … 15)', 'Most frames merged into one photo (at most 3 s of '
                                                        'light).']],
                  [34, 52, 84])]
    out += [pic('set_photo_astro', head='Astro', width=110 * mm),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['Duration', '<b>1 min</b>, 2 min', 'Length of the astro series.'],
                   ['Light frame steps', '4 EV, <b>3 EV</b>, 1.5 EV', 'Steps between the short and the 16 s '
                                                                     'frames, for lamps (chapter 5.5).'],
                   ['Astro WB', '<b>neutral sky</b>, warm, daylight, auto (shared)', 'Colour of the night sky.'],
                   ['Light colour', 'White, <b>Soft</b>, Full', 'Overexposed lights and car trails: white cores '
                                                               'or the colour of their glow.'],
                   ['Brightness', '<b>natural</b>, bright', 'How bright the astro photo looks.']],
                  [34, 52, 84])]
    out += [P('All formats', 'h2'),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['JPEG quality', '90, <b>95</b>, 100', '100 gives about 2× larger files.'],
                   ['Sharpening', 'Off, Low, <b>Normal</b>, Strong', 'Lens sharpening without white halos. Astro: '
                                                                    'adaptive, no dark rings around stars and '
                                                                    'lights. Off also switches off the camera\'s '
                                                                    'own sharpening.'],
                   ['Local contrast', 'Off, Low, <b>Normal</b>, Strong', 'Crisper text and texture, without halos. '
                                                                        'HDR+ only, never in Astro.'],
                   ['AE: max clipped %', '<b>0.1</b>', '0.1 = almost nothing clips (a bare bulb makes the rest '
                                                       'darker), 1 = small lights may clip.']],
                  [34, 52, 84])]
    out += [pic('set_photo2', head='Time-lapse', width=110 * mm),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['Time-lapse', '<b>Off</b>, On', 'On: the shutter starts and stops a time-lapse series '
                                                   '(chapter 5.6).'],
                   ['Interval s', '<b>5</b>', 'Time between two shots, in seconds.'],
                   ['frames', '<b>300</b> (0 = until stopped)', 'Number of shots in the series.'],
                   ['Time-lapse AE', '<b>locked at start</b>, each shot (smoothed), keep shutter',
                    'Chapter 5.6.']],
                  [34, 52, 84])]
    out += [PageBreak(), pic('set_video_top', head='7.2 VIDEO', width=110 * mm),
            pic('set_video', width=110 * mm,
                caption='Further down in VIDEO: Fill lost frames, Preview, Codec, Conform to 30 fps and Sound '
                        'offset ms.'),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['Resolution', '1080p, <b>4K</b>', ''],
                   ['fps', '<b>29.8</b>', 'Frame rate (4K and photo mode: at most 29.9).'],
                   ['Self-timer s', '<b>0</b> (off)', 'Countdown before the recording starts; stopping is '
                                                       'immediate. The same value as in PHOTO.'],
                   ['video Mbit/s', '<b>0 = auto</b> (max: what the phone allows)',
                    'Auto: 80 Mbit/s for 4K, 20 for 1080p.'],
                   ['Bitrate mode', '<b>VBR</b>, CBR', 'Chapter 6.'],
                   ['Fill lost frames', '<b>off</b>, on', 'Chapter 6.'],
                   ['Preview', '<b>1920</b>, 1280, 960, 720', 'Width of the live picture (the video is not '
                                                                'changed). Smaller = less load on the camera.'],
                   ['Codec', '<b>H.264</b>, HEVC', 'HEVC: smaller files at the same quality.'],
                   ['Conform to 30 fps', '<b>on</b>, off (real timing)', 'Off keeps the real timing (29.8 fps).'],
                   ['Sound offset ms', '<b>auto</b> (empty)', 'This phone only: audio delay correction '
                                                              '(chapter 6).']],
                  [34, 52, 84])]
    out += [pic('set_look', head='7.3 WB · TONE · FOCUS', width=125 * mm),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['White balance', '<b>auto shared</b>, auto, K, daylight, cloudy, shade, incandescent, '
                                     'fluorescent, copy',
                    '<b>auto shared</b>: measured when you press AE and then the same on all phones (best for '
                    'stereo). <b>auto</b>: every phone on its own. <b>K</b>: a colour temperature (WB K, tint). '
                    '<b>copy</b>: the CONTROL phone\'s current values on all phones (press Lock WB).'],
                   ['Lock WB', 'button', 'Keeps the current white balance.'],
                   ['Calibrate WB', 'button', 'Measures the camera presets (3 s) so that Kelvin values are '
                                              'accurate. Done automatically the first time a K value is used.'],
                   ['Tone', '<b>standard</b>, soft, strong', 'Tone curve of the camera JPEG; soft keeps more '
                                                              'highlight detail.'],
                   ['Focus', '<b>auto</b>, manual', 'Manual: the distance in metres (Manual focus m).']],
                  [30, 52, 88])]
    out += [PageBreak(), pic('set_system', head='7.4 SYSTEM', width=110 * mm),
            pic('set_system2', width=110 * mm),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['Standby after s', '<b>120</b> (min 10)', 'Time without use before the cameras switch off.'],
                   ['Photo JPEG', '<b>camera</b>, app (from YUV)', 'app: for phones whose camera JPEG disturbs '
                                                                    'the frame timing (Pixel 4). Phones where every '
                                                                    'camera JPEG does so (Beam Pro) use app JPEG '
                                                                    'by themselves.'],
                   ['Burst single DNGs', '<b>off</b>, save (~300 MB)', 'Also saves every frame of an HDR+ / Astro '
                                                                      'burst (for tests; about 300 MB per photo).'],
                   ['DNG compression', 'off, <b>lossless</b>', 'Identical raw data in about 40 % of the size '
                                                               '(single frames about 17 %). Chapter 9.'],
                   ['GPU merge', 'Off, <b>On</b>, Check', 'Merging and developing HDR+ / Astro photos on the '
                                                          'graphics chip (much faster). Check: both, for tests '
                                                          'only (slower).'],
                   ['Anti-flicker', '<b>Off</b>, 50 Hz, 60 Hz', 'Against stripes under mains lamps: exposures of '
                                                               '10 ms (60 Hz: 8.3 ms) or longer become whole steps '
                                                               '(10, 20, 30 ms), the ISO keeps the brightness. Choose '
                                                               'the mains frequency of your country.'],
                   ['Same brightness on all phones', '<b>on</b>, off', 'HDR+: the CONTROL phone\'s rendering (white '
                                                                       'balance, brightness, shadows, black point) '
                                                                       'is used by all phones, so the same objects '
                                                                       'get the same brightness in both images. '
                                                                       'Off: every phone develops its own image '
                                                                       '(e.g. different phone models).'],
                   ['JPEG AE learning (experimental)', '<b>off</b>, on', 'For phones whose JPEGs come out darker '
                                                                         'or brighter than the preview showed (e.g. '
                                                                         'Pixel 8 Pro main lens): every phone learns '
                                                                         'a correction per lens.'],
                   ['OIS factor (HDR+ handheld)', '<b>30</b>', 'How much the lens stabilisation reduces hand '
                                                               'shake. Higher = longer handheld long frames, more '
                                                               'light, more risk of blur (chapter 5.4).']],
                  [34, 52, 84])]
    out += [PageBreak(), pic('set_system_long', head='Long-frame test (HDR+)', width=110 * mm),
            P('HDR+ long frames (chapter 5.4) need this test on every phone: once per phone, and again after a '
              'system update. Each phone measures when its long frames start and how long they last, then checks '
              'the values with real long frames; only checked values are kept. The phones then time their long '
              'frames so that they land together.'),
            *steps(['Switch to <b>PHOTO</b> and choose <b>Format → HDR+</b>. Any light is fine.',
                    'Put the phones down so that they do not move (a tripod or a table).',
                    'On the CONTROL phone: Settings → SYSTEM → <b>Run the test</b>. It runs on all phones and '
                    'takes about 25 s; the live picture stops several times for up to 3 s.',
                    'The result is shown in large letters: <b>PASSED</b> or <b>FAILED</b> (per phone in the '
                    'message).']),
            P('A failed test clears the values of that phone: HDR+ then uses no long frames until the test is run '
              'again. <b>Reset</b> = no long frames on this phone. The measured values cannot be typed; they are '
              'in the info files (Info/longtest_*.csv).')]
    out += [PageBreak(), pic('set_system_sync', head='Sync and Leveller', width=110 * mm),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['Frame alignment', '<b>On</b>, Off (tests only)', 'Keeps the frames of all phones in step. '
                                                                     'Keep it <b>On</b>.'],
                   ['Sync controller', '<b>P + rate</b>, Classic (V0.107)', 'P + rate: steady frame alignment, '
                                                                          'also between different phone models. '
                                                                          'Classic: the controller of V0.107, kept '
                                                                          'as an option.'],
                   ['Timestamp offset ms', '<b>0</b> (−50 … +50)', 'This phone only, for each lens. + = its '
                                                                  'pictures are really later than their '
                                                                  'timestamps say. Only for pairs of different '
                                                                  'models (e.g. Beam Pro with a Pixel), measured '
                                                                  'with a fast LED or a rotating display. A camera '
                                                                  'phone has it in its own settings (gear).'],
                   ['Leveller', '<b>On</b>, Off', 'The horizon line and the tilt on every phone (below).'],
                   ['Moving line', '<b>On</b>, Off', 'The line that stays on the real horizon.'],
                   ['Dashed line', '<b>On</b>, Off', 'A fixed line across the middle of the picture.'],
                   ['Level offset ° / Pitch offset °', '<b>0</b>', 'This phone only: the leveller\'s correction '
                                                                  '(below). A camera phone has them in its own '
                                                                  'settings (gear).']],
                  [34, 52, 84]),
            PageBreak(),
            pic('set_system_level', head='Leveller', width=110 * mm),
            P('The leveller draws a line on every phone\'s live picture that stays on the real horizon; it is '
              '<b>green</b> when the phone is level within 0.5°. Beside it the phone shows its <b>level</b> (tilt '
              'to the side) and its <b>pitch</b> (↕, tilt up or down) in degrees. The CONTROL phone also shows the '
              'left - right differences at the bottom (yellow above 0.5°), so you can align both phones on the '
              'bar. The leveller uses the phone\'s accelerometer: after touching the phone, keep it still for a '
              'moment before reading the values.'),
            P('Every phone\'s sensor is mounted slightly differently, so each phone has its own <b>Level offset</b> '
              'and <b>Pitch offset</b>, which are subtracted from what its sensor reads. They are set on each phone '
              'separately:'),
            *bullets(['<b>Type them</b>: hold the phone really level (e.g. aimed at a sea horizon, with the dashed line aligned with the horizon) and type the '
                      'values the leveller shows. From then on it shows 0 in that position. A spirit level on the '
                      'phone\'s edge gives only the level offset, not the pitch.',
                      '<b>Calibrate from sensor…</b>: shows a fixed dashed line on the live picture. Hold the phone '
                      'upright, as when taking photos (not lying flat), turn it until a real horizon (best: the '
                      'sea) lies on the dashed line, touch <b>CAPTURE</b>, then choose level, pitch or both. The '
                      'value at the moment of the touch is used; the other offset keeps its value.']),
            tip('Do not calibrate the phones lying flat on a table: the offsets of a phone lying flat are not the '
                'same as when it stands upright on the stereo bar.')]
    out += [PageBreak(), pic('set_system3', head='Other SYSTEM settings', width=110 * mm),
            pic('set_system_led', width=110 * mm),
            table([['Setting', 'Choices (default)', 'Meaning'],
                   ['Front lens', '<b>offered</b>, hidden', 'Hidden: the lens chips skip the selfie lens, so the '
                                                         'rear lenses are chosen faster (chapter 4).'],
                   ['Hardware keys as shutter', '<b>Off</b>, On', 'On the CONTROL phone, a Bluetooth selfie '
                                                                'remote, the phone\'s volume buttons or a USB '
                                                                'shutter (on some headphones) release the shutter '
                                                                'on all phones. The camera key, Enter and Space '
                                                                'work too. While On, the volume buttons do not '
                                                                'change the volume. Works while SyncCamPhone is '
                                                                'on screen.'],
                   ['Remote trigger', 'button', 'Chapter 8 (not in RE_SyncCamPhone).'],
                   ['LED test', 'Wi-Fi asym us, LED s, LED capture', 'Technical timing test with a fast LED '
                                                                     '(chapter 10.3).'],
                   ['Info', '', 'Table of all phones, clock graph and log (useful when something does not '
                                'work).'],
                   ['Reset &amp; backup', 'buttons', 'Save, load and reset settings and calibrations (chapter '
                                                     '7.5).'],
                   ['About', '', 'Version, authors and licence; a tap opens the GitHub page.']],
                  [34, 52, 84])]
    out += [PageBreak(), P('7.5 Reset &amp; backup', 'h2'),
            P('At the end of SYSTEM (CONTROL phone) and at the end of a camera phone\'s own settings. The left '
              'column is for the <b>settings</b>, the right one for the <b>calibrations</b>. <b>Save</b> is at '
              'the top, since you should save the settings before resetting them.'),
            pic('set_reset', width=110 * mm if CUR['lang'] == 'en' else 90 * mm,
                caption='Reset &amp; backup on the CONTROL phone. A camera phone shows only the calibrations column.'),
            table([['', 'What it contains'],
                   ['Settings', 'Everything set on the CONTROL phone (all four tabs). A settings file can be loaded '
                                'on any phone, e.g. to give your settings to a friend.'],
                   ['Calibrations', '<b>This phone only</b>: what it measured or learnt itself - the clock speed '
                                    'compared with each CONTROL phone, the frame rate and line step, timestamp and '
                                    'sound offsets, the telephoto zoom, the white balance calibration, the astro '
                                    'correction and the position of the floating remote buttons.']], [34, 136]),
            Spacer(1, 3 * mm),
            *bullets(['<b>Save settings</b> / <b>Save calibrations</b>: writes a new text file to '
                      '<b>Download/SyncCamPhone/Backup</b>, e.g. settings_Pixel-7a-D1D4_20261206_0930.txt. Older '
                      'files are kept.',
                      '<b>Load …</b>: Android\'s file picker opens at the Backup folder. Choose a file; a message '
                      'shows which phone it comes from and when it was saved. After <b>Load</b> the screen restarts '
                      'with the loaded values. Calibrations from another phone get an extra warning: they belong '
                      'to the phone that measured them.',
                      '<b>Reset settings</b>: all settings back to the defaults. With <b>also on the camera '
                      'phones</b> (ticked by default) the connected camera phones forget their stored CONTROL '
                      'settings too, so a camera phone that later becomes the CONTROL phone starts with the '
                      'defaults. The camera phones display <b>Settings reset by the CONTROL</b>. A camera phone '
                      'has no Save settings button: if it was used as the CONTROL phone before and you want to '
                      'keep those settings, start it once as the CONTROL phone and save them beforehand.',
                      '<b>Reset calibrations</b>: deletes the calibrations of this phone only, after a warning. '
                      'The sync then starts again like the first time (red at first).']),
            tip('The files are plain text and need no permission. Copy the Backup folder to your PC together with '
                'the photos: after a new installation, <b>Load</b> brings everything back.')]
    return out


def ch_remote():
    return [
        h1('8. Remote trigger (experimental)'),
        P('With the remote trigger you can take stereo photos or videos with another camera app: <b>Google '
          'Camera</b> (e.g. Night Sight or Portrait mode) or <b>Blackmagic Camera</b> (its many video settings). '
          'SyncCamPhone switches its own cameras off but keeps the clock sync running in the background. A floating '
          '<b>3D</b> button on the CONTROL phone presses the other app\'s shutter or record button on all phones at '
          'the same moment.'),
        P('The remote trigger exists only in <b>SyncCamPhone</b>. In <b>RE_SyncCamPhone</b> the SYSTEM tab shows '
          '"Not available in this version of the app".'),
        warn('The other app takes the photo or starts the video 0 to 2 frames (0 to about 70 ms) after the press, '
             'differently on each phone, and its video frames are not kept in sync. Use the remote trigger for '
             '<b>still scenes</b> (landscapes, buildings); for moving subjects use SyncCamPhone\'s own modes.'),
        P('One-time setup', 'h2'),
        *steps(['On <b>every phone</b>: Android Settings → Apps → SyncCamPhone → three-dot menu '
                '→ <b>Allow restricted settings</b>.',
                'On every phone: Settings → Accessibility → SyncCamPhone → <b>on</b>. The app uses '
                'this only to press the button of the camera app while the remote trigger is running.',
                'On the <b>CONTROL phone</b>: allow <b>display over other apps</b> when the app asks (needed for the '
                'floating button).']),
        P('Use', 'h2'),
        *steps(['In SyncCamPhone on the CONTROL phone: Settings → SYSTEM → <b>Start remote trigger</b>.',
                'Open the camera app (e.g. Google Camera) on all phones and choose the same photo/video mode and '
                'settings.',
                'Drag the floating <b>3D</b> button away from the open app\'s own buttons so that it does not '
                'cover them. Wait until the 3D button turns green, then tap it. All phones press the shutter (or '
                'record button) 0.4 s later, at the same moment.',
                'To stop: return to SyncCamPhone on the CONTROL phone and press <b>Stop remote trigger</b>. The '
                'normal cameras and the sync start again.']),
        P('Colour of the 3D button', 'h2'),
        button_colours(),
        P('The numbers show how many camera phones have a good clock sync, out of all camera phones (a stereo '
          'pair shows 1/1 or 0/1; yellow appears only with two or more camera phones). If the button is not '
          'green, wait a few seconds; tapping it anyway gives photos that may not be in sync.'),
    ]


def ch_files():
    return [
        h1('9. Files'),
        P('Every phone saves its own files in <b>Download/SyncCamPhone</b>. The number is the same on all phones '
          'for the same photo or video; the ending tells the side.'),
        table([['File', 'Content'],
               ['3D_img_0012-l.jpg', 'Photo #12 of the left phone (-r: right phone).'],
               ['3D_img_0012-l.dng', 'Raw photo (Save DNG on), or the merged 16-bit DNG of an HDR+ / Astro photo.'],
               ['3D_vid_0003-l.mp4', 'Video #3 of the left phone.'],
               ['Timelapse_0120/3D_img_0120-l.jpg', 'Photos of a time-lapse series, in its own folder.'],
               ['Frames/3D_img_0012_frame0-l.dng', 'Single frames of a burst (only with experimental Burst single DNGs, and '
                                                    'Astro).'],
               ['Info/3D_img_0012_info-l.txt', 'Technical information (exposures, timing, merge).'],
               ['Mono/2D_img_0005.jpg', 'Photos and videos of the MONO mode.']], [62, 108]),
        P('DNG files', 'h2'),
        P('The DNG files are compressed without loss (SYSTEM → <b>DNG compression: lossless</b>): the raw data '
          'are identical, the files about 40 % of the size (single frames about 17 %). Each DNG contains the app\'s JPEG as its preview and the photo\'s colour data, so raw '
          'editors show colours close to the JPEG.'),
        tip('<b>RawTherapee</b> ignores the tone curve stored in a DNG, so the picture first looks flat and dark. '
            'In the Exposure tool choose <b>Auto-Matched Tone Curve</b>: RawTherapee then matches the embedded '
            'JPEG.'),
        P('Copying to a PC', 'h2'),
        *steps(['Connect each phone with a USB cable and choose <b>File transfer</b> on the phone.',
                'Copy <b>Download/SyncCamPhone</b> from both phones into one folder on the PC.',
                'Stereo software pairs the left and right files by the same number and the -l / -r ending.']),
        tip('The numbering continues after the highest number found on any phone, also in the folder of earlier '
            'versions (Download/CamSyncProbe). If you delete all the previous images taken with SyncCamPhone on all phones, it starts again at 0001; '
            'copy the files to the PC first, otherwise new photos get the same numbers as old ones.'),
        P('RE_SyncCamPhone and the file numbers', 'h2'),
        P('RE_SyncCamPhone has no permission to read photos and videos, so it does not see the files of '
          'SyncCamPhone or of other apps. At the start it therefore asks once (<b>File numbers</b>) for the folder '
          'Download/SyncCamPhone: tap <b>Choose folder</b>, then <b>Use this folder</b> and <b>Allow</b>. Then '
          'its numbers continue after all files in that folder.'),
        P('If a number already exists on a phone without the app seeing it, Android saves the new file as '
          '<b>… (1)</b>. The CONTROL phone then shows a yellow note (e.g. <b>3D_img_0006-r.jpg already existed, '
          'saved as 3D_img_0006-r (1).jpg</b>), and the next number continues after the existing files. Rename '
          'that one file on the PC so that the pair matches.'),
    ]


def ch_trouble():
    rows = [['Problem', 'What to do'],
            ['SYNC stays red', 'Check that all phones are on the same Wi-Fi (the hotspot of one of the phones) and '
                               'that SyncCamPhone is open on them. Wait 20–40 s after starting.'],
            ['The camera phone\'s picture flickers', 'It is on another Wi-Fi than the CONTROL phone: connect it to '
                                                     'the same network.'],
            ['SYNC is yellow', 'Normal for a few seconds after the start or after a mode change (frames are '
                               'being aligned).'],
            ['Sync lost after a while', 'The CONTROL phone\'s screen went off or another app was opened: return '
                                        'to SyncCamPhone; the cameras reconnect.'],
            ['"Not in sync - photo not taken"', 'The phones were not in sync within 8 s after the press. Wait for '
                                                'the green SYNC and press again (chapter 5.1).'],
            ['Red note "Both LEFT / Both RIGHT"', 'Two phones chose the same side: restart one of them with the '
                                                  'other side (chapter 2).'],
            ['Red note "Different lens"', 'A camera phone has used another lens than the CONTROL phone for more '
                                           'than 3 s (chapter 4).'],
            ['Red note "… not available … on this phone - Main used"', 'This lens does not work in this mode on '
                                                                     'this phone; Main is used. Use the lens in '
                                                                     'the mode named in the note.'],
            ['Note "Still saving the previous photo"', 'A phone has not saved the last photo yet: wait a moment '
                                                       'and press again (chapter 5.1).'],
            ['Time-lapse: "interval too short"', 'Saving a shot takes longer than the interval. The series goes '
                                                 'on and waits for every shot; choose a longer interval '
                                                 '(chapter 5.6).'],
            ['Something behaves oddly after many changes', 'SYSTEM → Reset &amp; backup: <b>Save settings</b> '
                                                           'first, then <b>Reset settings</b> (chapter 7.5).'],
            ['Pictures of the two phones differ in brightness or colour', 'Press AE again; use <b>auto '
                                                                          'shared</b> white balance and <b>Same '
                                                                          'brightness on all phones: on</b>.'],
            ['The photo takes long to appear', 'HDR+ and Astro merge several frames: a few seconds '
                                               '(Astro longer). Keep <b>GPU merge On</b>.'],
            ['HDR+ in the dark uses no long frames', 'Run the <b>Long-frame test</b> (chapter 7.4). A red note '
                                                     '"Long-frame test FAILED" means that phone needs the test '
                                                     'again.'],
            ['HDR+ photo is blurred in the dark', 'Hold the phones steadier or use a tripod; a lower <b>Night '
                                                  'shutter</b> or <b>OIS factor</b> gives shorter frames.'],
            ['Astro photo is blurred', 'The phones moved: use a stable tripod, do not touch them during the '
                                       'series, avoid wind.'],
            ['Faces look blurred', 'Use HDR+ (moving parts are taken from one frame), or JPEG with Slowest '
                                   'shutter 1/60 s or 1/125 s for fast movement (chapter 5.3).'],
            ['Note "Not enough light"', 'Use HDR+, brighten with the brightness or ISO slider, or raise Max ISO / '
                                        'Slowest shutter and press AE again (chapter 5.3).'],
            ['Dark areas are noisy', 'Use HDR+ or Astro instead of JPEG.'],
            ['The phone is full', 'Copy the files to a PC and delete them on the phone. Keep <b>DNG compression: '
                                  'lossless</b> and turn off <b>Burst single DNGs</b> (300 MB per photo).'],
            ['Cameras switched off', 'Standby: tap the CONTROL screen.'],
            ['The leveller is not at 0 on a level phone', 'Set the phone\'s Level / Pitch offset (chapter 7.4, '
                                                          'Leveller).'],
            ['The 3D button does not appear', 'Allow display over other apps for SyncCamPhone on the CONTROL phone '
                                              '(RE_SyncCamPhone has no remote trigger).'],
            ['A Bluetooth remote changes the volume', 'Turn on SYSTEM → <b>Hardware keys as shutter</b> on the '
                                                      'CONTROL phone (chapter 7.4).'],
            ['Yellow note "… already existed, saved as … (1)"', 'A photo with this number was already on that '
                                                              'phone (chapter 9). The next numbers continue '
                                                              'after it.'],
            ['Installation: "not compatible"', 'The phone has Android 9 or older; SyncCamPhone needs Android 10 '
                                                'or newer.'],
            ['A new phone model does not sync', 'Run the troubleshooting tests on it (chapter 10.3).']]
    tests = [['Test', 'Where', 'What it shows'],
             ['Camera info', 'Probe', 'All cameras and lenses of the phone and what they support (formats, '
                                      'sizes, frame rates, exposure range).'],
             ['Timing test', 'Probe', 'Whether the phone\'s camera can be kept in sync: how exactly its frames '
                                      'follow a set frame time.'],
             ['Dark frames (ISO noise test, ~2.5 min)', 'Probe', 'The sensor noise and warm pixels at several ISOs, '
                                                                 'short and 16 s frames (cover the camera with a '
                                                                 'dark cloth). Used to tune Astro for a new phone '
                                                                 'model.'],
             ['Physical RAW test (wide / tele, ~2 min)', 'Probe', 'Whether the ultra-wide and the telephoto '
                                                                  'deliver their own raw images.'],
             ['Astro start-timing test (~7 min)', 'Probe', 'How exactly the phone starts a series of long '
                                                           'exposures; the result is kept and used to start '
                                                           'Astro series together.'],
             ['Long-frame test (HDR+)', 'SYSTEM', 'When the phone\'s long frames start and how long they last '
                                                  '(chapter 7.4). Needed for HDR+ long frames.'],
             ['LED test', 'SYSTEM', 'The real synchronisation of two phones, filmed with a fast LED (needs an '
                                    'LED blinking at a known rate). The result gives the Wi-Fi asymmetry.'],
             ['Frame alignment: Off (tests only)', 'SYSTEM', 'Switches the frame alignment off, to compare. Keep it '
                                                             'On for normal use.'],
             ['Info', 'SYSTEM', 'Table of all phones, the clock graph and the log.']]
    return [h1('10. Tips and troubleshooting'),
            P('10.1 Good stereo pictures', 'h2'),
            *bullets(['Keep the phones level and parallel; the lenses at the same height. The leveller (chapter '
                      '7.4) helps.',
                      'With the phones side by side in landscape, the lens distance is about the length of a phone '
                      '(L, typically 15 cm). At 28 mm focal length (FL, 35 mm equivalent) this suits objects from '
                      'about 4 m away and more. The closest object distance is about 30 × L × FL / 35 (here 30 × '
                      '0.15 m × 28 / 35 ≈ 3.6 m). Overlapping the phones decreases the lens distance, so closer '
                      'objects can be taken. Such images should be corrected by suitable automatic alignment '
                      'software like StereoPhoto Maker or StereoMate (https://github.com/crunchy3d/StereoMate).',
                      'Avoid very close objects at the picture edges: they are hard to view in 3D.',
                      'For video, avoid panning: keep the rig steady or use a tripod. Each movement may be corrected '
                      'differently by each camera\'s OIS and cause stereo misalignment.',
                      'Battery: the role of a phone (CONTROL or CAMERA) makes almost no difference, and neither '
                      'does the hotspot. Heat matters more: in the sun or after long series the phones get warm '
                      'and use more power.']),
            P('10.2 Problems', 'h2'),
            table(rows, [55, 115]),
            PageBreak(),
            P('10.3 Troubleshooting tests', 'h2'),
            P('The app contains several tests that help to find out why a phone model does not work as expected. '
              'Start <b>Probe (camera tests)</b> on the start screen for the camera tests; the others are in the '
              'SYSTEM settings. The Probe reports are saved in <b>Download/SyncCamPhone</b>; <b>Share</b> sends them '
              '(e.g. by e-mail). '
              'If you want help with a phone model that is not listed in this manual, run the Probe tests '
              'and send the reports.'),
            pic('probe_screen', width=65 * mm, caption='The Probe screen. It is always shown in portrait: turn the phone upright to read it.'),
            table(tests, [48, 20, 102])]


def ch_appendix():
    rows = [['Tab', 'Setting', 'Default'],
            ['PHOTO', 'Lens / Aspect / Format / Save DNG', 'Main / 16:9 / JPEG / off'],
            ['', 'Self-timer s', '0 (off)'],
            ['', 'JPEG: Slowest shutter / Max ISO', '1/31 s / 400'],
            ['', 'HDR+: Indoor shutter / Indoor ISO', '1/31 s / 400'],
            ['', 'HDR+: Night shutter / Night ISO / Max frames', '1/4 s / 800 / 15'],
            ['', 'Astro: Duration / Light frame steps / Astro WB', '1 min / 3 EV / neutral sky'],
            ['', 'Astro: Light colour / Brightness', 'Soft / natural'],
            ['', 'JPEG quality / Sharpening / Local contrast', '95 / Normal / Normal'],
            ['', 'AE: max clipped %', '0.1'],
            ['', 'Time-lapse / interval / frames / AE', 'Off / 5 s / 300 / locked at start'],
            ['VIDEO', 'Resolution / fps / bit rate / mode', '4K / 29.8 / auto / VBR'],
            ['', 'Codec / Conform to 30 fps / Sound offset (this phone)', 'H.264 / on / auto'],
            ['', 'Fill lost frames / Preview', 'off / 1920'],
            ['WB · TONE · FOCUS', 'White balance / Tone / Focus', 'auto shared / standard / auto'],
            ['SYSTEM', 'Standby after s / Photo JPEG', '120 / camera'],
            ['', 'Burst single DNGs / DNG compression / GPU merge', 'off / lossless / On'],
            ['', 'Anti-flicker / Same brightness on all phones', 'Off / on'],
            ['', 'JPEG AE learning / OIS factor', 'off / 30'],
            ['', 'Frame alignment / Sync controller / Timestamp offset', 'On / P + rate / 0'],
            ['', 'Leveller / Moving line / Dashed line / offsets', 'On / On / On / 0'],
            ['', 'Front lens / Hardware keys as shutter', 'offered / Off']]
    return [h1('11. Appendix: default settings'), table(rows, [35, 80, 55], bold_first=True),
            Spacer(1, 8 * mm),
            Paragraph('SyncCamPhone – Damir Vrancic and Claude, ' + t(VERSION) + '.', S['small'])]


def build(lang):
    set_fonts(lang)
    TR.clear()
    CUR['lang'] = lang
    del MISSING[:]
    out = HERE.parent / (OUT_BASE + '_' + SUFFIX.get(lang, lang.upper()) + '.pdf')
    if lang != 'en':
        TR.update(json.load(open(HERE / 'lang' / (lang + '.json'), encoding='utf-8')))
    doc = Doc(str(out), pagesize=A4, leftMargin=20 * mm, rightMargin=20 * mm, topMargin=18 * mm,
              bottomMargin=20 * mm, title=t('SyncCamPhone User Manual'), author='Damir Vrancic and Claude',
              subject=t('Synchronised stereo photos and videos with Android phones'), lang=lang)
    fr = Frame(doc.leftMargin, doc.bottomMargin, doc.width, doc.height, id='f')
    doc.addPageTemplates([PageTemplate('cover', [fr], onPage=on_cover, autoNextPageTemplate='page'),
                          PageTemplate('page', [fr], onPage=on_page, autoNextPageTemplate='page')])
    story = cover() + contents()
    for ch in (ch_intro, ch_start, ch_main, ch_lenses, ch_photo, ch_video, ch_settings, ch_remote, ch_files,
               ch_trouble, ch_appendix):
        story += ch() + [PageBreak()]
    story.pop()
    doc.multiBuild(story)
    if TR:  # untranslated strings stay English (names shown in the app are kept on purpose)
        print('  %d strings kept in English' % len(dict.fromkeys(MISSING)))
    print(out)


def main():
    arg = sys.argv[1] if len(sys.argv) > 1 else 'en'
    if arg == 'extract':
        build('en')
        (HERE / 'lang').mkdir(exist_ok=True)
        json.dump(SEEN, open(HERE / 'lang' / 'strings_en.json', 'w', encoding='utf-8'), ensure_ascii=False,
                  indent=0)
        print(len(SEEN), 'strings')
        return
    for lang in (['en'] + LANGS if arg == 'all' else [arg]):
        build(lang)


if __name__ == '__main__':
    main()
