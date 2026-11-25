"""Synthetic scans and reference renders. Only host verification needs Pillow and PyMuPDF."""
import io
import pathlib
import sys
import pymupdf as pdf
from PIL import Image, ImageChops, ImageStat, ImageFilter, ImageOps
import zlib

root = pathlib.Path(sys.argv[2])
names = ("notes", "photo", "text", "mixed", "compact", "mono", "duplicate")
def generate():
    root.mkdir(exist_ok=True, parents=True)
    # Render a real text layout into a scanned page, including small type and fine rules.
    sheet = pdf.open()
    page = sheet.new_page(width=360, height=480)
    for y in range(24, 464, 15):
        page.insert_text((18,y), "Pagebud field notes: 0123456789 / contrast and fine detail", fontsize=8)
        page.draw_line((18,y+3),(338,y+3), color=(.7,.75,.8), width=.3)
    pix = page.get_pixmap(matrix=pdf.Matrix(4,4))
    notes = Image.frombytes("RGB",(pix.width,pix.height),pix.samples)
    # Deterministic photographic-style texture (not a camera photograph).
    noise = Image.effect_mandelbrot((1440,1920),(-2,-1.5,1,1.5),80)
    photo = Image.merge("RGB",(noise,noise.rotate(180),noise.transpose(Image.Transpose.FLIP_LEFT_RIGHT))).filter(ImageFilter.GaussianBlur(1))
    if len(sys.argv) == 4:
        with Image.open(sys.argv[3]) as camera:
            photo = ImageOps.fit(camera.convert("RGB"), (1440,1920))
    for name in names:
        doc = pdf.open()
        for n in range(2):
            page = doc.new_page(width=360,height=480)
            if name != "text":
                image = notes if name in ("notes","mixed","mono") else photo
                if n and name not in ("duplicate", "compact"):
                    image = ImageChops.offset(image, 0, 45)
                if name == "compact": image = image.resize((256,340))
                if name == "mono": image = notes.convert("1").convert("RGB")
                buf = io.BytesIO()
                image.save(buf,format="PNG" if name in ("mono","duplicate") else "JPEG", quality=45 if name=="compact" else 98)
                info = doc.get_new_xref()
                # Use a plain, explicit device color space (no ICC profile). Distinct
                # objects on successive pages exercise deduplication independently of reuse.
                raw = zlib.compress(image.tobytes()) if name in ("mono","duplicate") else buf.getvalue()
                doc.update_object(info, f"<< /Type /XObject /Subtype /Image /Width {image.width} /Height {image.height} /BitsPerComponent 8 /ColorSpace /DeviceRGB >>")
                doc.update_stream(info,raw,compress=0)
                doc.xref_set_key(info,"Filter","/FlateDecode" if name in ("mono","duplicate") else "/DCTDecode")
                if name == "photo":
                    doc.xref_set_key(info, "Decode", "[0 1 0 1 0 1]")
                res = int(doc.xref_get_key(page.xref,"Resources")[1].split()[0])
                doc.xref_set_key(res,"XObject",f"<< /Pic {info} 0 R >>")
                ops = b"q 360 0 0 480 0 0 cm /Pic Do Q\n"
                stream = doc.get_new_xref()
                doc.update_object(stream,"<<>>")
                doc.update_stream(stream,ops)
                doc.xref_set_key(page.xref,"Contents",f"{stream} 0 R")
            if name in ("mixed","text"):
                for y in range(22,440,18):
                    page.insert_text((16,y),f"Searchable row {y}",fontsize=8)
                    page.draw_rect(pdf.Rect(8,y-4,12,y),fill=(.2,.4,.8))
            if n: page.set_rotation(90)
        doc.save(root/(name+".pdf"),deflate=name=="compact",garbage=4 if name=="compact" else 0)

def verify():
    for name in names:
        with pdf.open(root/(name+".pdf")) as src:
            for level in ("LOW","MEDIUM","HIGH"):
                with pdf.open(root/(name+"-"+level+".pdf")) as dst:
                    assert len(src)==len(dst)
                    for a,b in zip(src,dst):
                        assert a.rect==b.rect and a.rotation==b.rotation and a.get_text()==b.get_text()
                        assert a.get_drawings()==b.get_drawings()
                        pa,pb = a.get_pixmap(),b.get_pixmap()
                        original,result = [Image.frombytes("RGB",(p.width,p.height),p.samples) for p in (pa,pb)]
                        mae = sum(ImageStat.Stat(ImageChops.difference(original,result)).mean)/3
                        assert mae < (0.01 if name in ("mono","text","compact") else 15), (name,level,mae)
                        if name=="notes":
                            # Detect erased/faded print on the white page separately from global error.
                            ink=original.convert("L").point(lambda v: 255 if v<160 else 0)
                            assert ImageStat.Stat(result.convert("L"),ink).mean[0] < 175
                        if a.number==0 and level=="MEDIUM": print(f"{name} render MAE {mae:.2f}/255")
                    if name=="duplicate":
                        assert dst[0].get_images()[0][0]==dst[1].get_images()[0][0]
if sys.argv[1]=="generate": generate()
else: verify()
