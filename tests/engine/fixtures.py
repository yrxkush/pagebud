"""Generate non-sensitive fixtures or verify engine outputs with independent readers."""
import pathlib
import secrets
import subprocess
import sys

import fitz

root = pathlib.Path(sys.argv[2])
def pdf(name):
    return str(root / (name + ".pdf"))

if sys.argv[1] == "generate":
    root.mkdir(parents=True, exist_ok=True)
    doc = fitz.open()
    doc.new_page(width=612, height=792).insert_text((50, 75), "First sheet")
    doc.new_page(width=420, height=595).insert_text((50, 75), "Second sheet")
    doc[0].insert_link(dict(kind=fitz.LINK_GOTO, **{"from":fitz.Rect(45,60,150,80)}, page=1))
    doc[0].insert_link(dict(kind=fitz.LINK_URI, **{"from":fitz.Rect(45,100,150,120)}, uri="https://example.org/"))
    doc[1].add_highlight_annot(doc[1].search_for("Second sheet"))
    doc.set_toc([[1,"Start",1],[2,"Next",2]])
    doc.set_metadata({"title":"Checks"})
    doc.save(pdf("a"))
    for name, password in (("locked",secrets.token_hex(16)), ("owner","")):
        doc.save(pdf(name),encryption=fitz.PDF_ENCRYPT_AES_128,owner_pw=secrets.token_hex(16),user_pw=password,permissions=0)
    doc = fitz.open()
    page = doc.new_page(width=850, height=400)
    page.insert_text((45,80), "Third sheet")
    page.draw_rect(fitz.Rect(25,100,600,300),color=(1,0,0))
    doc.save(pdf("b"))
    doc = fitz.open()
    doc.new_page()
    stream = doc.get_new_xref()
    doc.update_object(stream,"<<>>")
    doc.update_stream(stream,b"q 0 0 10 10 re S Q\n" * 100000,compress=0)
    doc.xref_set_key(doc[0].xref,"Contents",f"{stream} 0 R")
    doc.save(pdf("uncompressed"))
    (root/"bad.pdf").write_bytes(b"this is no document")
    doc = fitz.open()
    for i in range(600):
        doc.new_page(width=420, height=595).insert_text((30,50),f"Sheet {i+1}")
    doc.save(pdf("large"))
    doc = fitz.open()
    doc.new_page(width=420, height=595)
    obj = doc.get_new_xref()
    doc.update_object(obj,"<<>>")
    doc.update_stream(obj,b"% page drawing parameters\n" * 1400000,compress=0)
    doc.xref_set_key(doc[0].xref,"Contents",f"{obj} 0 R")
    doc.save(pdf("heavy"))
elif sys.argv[1] == "verify":
    with fitz.open(pdf("assembled")) as doc:
        assert len(doc)==4
        assert [p.get_text().strip() for p in doc]==["Second sheet","Third sheet","First sheet","Second sheet"]
        assert [int(p.mediabox.width) for p in doc]==[420,850,612,420]
        assert [p.rotation for p in doc]==[90,0,0,270]
        assert [l.get("page") for l in doc[2].get_links() if l["kind"]==fitz.LINK_GOTO]==[0]
        assert any(l.get("uri")=="https://example.org/" for l in doc[2].get_links())
        assert len(list(doc[0].annots()))==1
        assert doc.get_toc()==[[1,"Start",3],[2,"Next",1]]
    assert subprocess.check_output(["pdftotext",pdf("assembled"),"-"]).decode().count("Second sheet")==2
    with fitz.open(pdf("extracted")) as doc:
        assert len(doc)==1 and doc[0].get_text().strip()=="First sheet"
        assert not any(l["kind"]==fitz.LINK_GOTO for l in doc[0].get_links())
        assert doc.metadata["title"]=="Checks"
    with fitz.open(pdf("compressed")) as small, fitz.open(pdf("uncompressed")) as large:
        assert small[0].read_contents()==large[0].read_contents()
        assert pathlib.Path(pdf("compressed")).stat().st_size < pathlib.Path(pdf("uncompressed")).stat().st_size//10
    with fitz.open(pdf("reverse")) as doc:
        assert len(doc)==600 and doc[0].get_text().strip()=="Sheet 600" and doc[-1].get_text().strip()=="Sheet 1"
    with fitz.open(pdf("heavy")) as src, fitz.open(pdf("disk-backed")) as dst:
        assert src[0].read_contents()==dst[0].read_contents()
    for i in range(2):
        with fitz.open(pdf("split"+str(i))) as dst:
            assert len(dst)==1 and dst[0].get_text().strip()==["First sheet","Second sheet"][i]
    print("Independent PyMuPDF and Poppler output checks passed.")
