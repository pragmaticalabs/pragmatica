#!/bin/bash
pwd; ls | head -3; which mvn java; ls -d .m2-local; nproc; mvn -v | head -3; git rev-parse --short HEAD
