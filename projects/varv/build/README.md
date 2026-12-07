# build/varv/src

A link to ../../src, for one reason: Tern finds varv's source from the real
path of the `varv` it runs, as `<bin>/../../build/varv/src`, the layout varv had
inside ~/guix (desktop/bin/varv beside desktop/build/varv). It stays until the
installed Tern looks for `<bin>/../src` too; then delete this directory.
