#!/usr/bin/env python3
"""Minify aman aset Nada: buang baris kosong + indentasi awal.
Tidak menyentuh isi baris, jadi JS/template/CSS tidak berubah makna."""
import pathlib, sys
src = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
out = "\n".join(line.strip() for line in src.splitlines() if line.strip())
pathlib.Path(sys.argv[2]).write_text(out, encoding="utf-8")
