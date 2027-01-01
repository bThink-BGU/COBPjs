# About

## Version

COBPjs 0.7.0, built from source (see [Getting started](getting-started.md)). The releases up to 0.6.15, including those on [JitPack](https://jitpack.io/#bThink-BGU/COBPjs), have an earlier API (see [Migrating from the old API](migration.md)).

[![](https://jitpack.io/v/bThink-BGU/COBPjs.svg)](https://jitpack.io/#bThink-BGU/COBPjs)

## Licence

* COBPjs is open sourced under the [MIT license](http://www.opensource.org/licenses/mit-license.php). If you use it in a system, please provide a link to [the project page](https://github.com/bThink-BGU/COBPjs) somewhere in the documentation/system about section.
* COBPjs uses the BPjs. Project page and source code can be found [here](https://github.com/bThink-BGU/BPjs).
* COBPjs uses the Mozilla Rhino JavaScript engine. Project page and source code can be found [here](https://developer.mozilla.org/en-US/docs/Mozilla/Projects/Rhino).

## How to cite

To cite the paper on COBP:

```bibtex
@article{cobp,
title = {Context-Oriented Behavioral Programming},
journal = {Information and Software Technology},
volume = {133},
pages = {106504},
year = {2021},
issn = {0950-5849},
doi = {https://doi.org/10.1016/j.infsof.2020.106504},
url = {https://www.sciencedirect.com/science/article/pii/S095058492030094X},
author = {Achiya Elyasaf},
keywords = {Behavioral programming, Scenario-based programming, Programming paradigm, Context awareness, Context-oriented programming, Context-Oriented Behavioral Programming}
}
```

To cite the repository in publications:

```bibtex
@misc{cobpjs,
  author = {Achiya Elyasaf},
  title = {COBPjs: Context-oriented behavioral programming in JavaScript},
  year = {2021},
  publisher = {GitHub},
  journal = {GitHub repository},
  howpublished = {\url{https://github.com/bThink-BGU/COBPjs}},
}
```

## Links

* [COBP Paper](https://www.sciencedirect.com/science/article/pii/S095058492030094X) introducing COBP, COLSC, and COBPjs.
* [A presentation at MORSE18](https://youtu.be/eqwhFPQfDjk) introduces COLSC and the paper "A Context-Based Behavioral Language for IoT".
* [COLSC paper](http://ceur-ws.org/Vol-2245/morse_paper_6.pdf) introduces the LCS implementation for COBP.
* [SampleProgram](https://github.com/bThink-BGU/COBPjs/tree/develop/src/test/resources/SampleProgram) sample usage of many language idioms.
* [Tic-Tac-Toe](https://github.com/bThink-BGU/COBPjs/tree/develop/src/test/resources/TicTacToe) introduces a COBP implementation of the game.
* [Hot-Cold](https://github.com/bThink-BGU/COBPjs/tree/develop/src/test/resources/HotCold) introduces a COBP implementation of an extended hot-cold example.
* [A main class](https://github.com/bThink-BGU/COBPjs/blob/develop/src/test/java/il/ac/bgu/cs/bp/bpjs/context/Main.java) that runs the examples.
* Written before this version, so expect the earlier API: [Checkers](https://github.com/AlmogZhivov/Checkers-COBP), a COBP implementation of the Checkers game, and the template project [SampleBPProject](https://github.com/achiyae/SampleBPProject) (branch `COBP`).
* [BPjs documentation and tutorials](http://bpjs.readthedocs.io/en/master/) - a great starting point for BP.
* [Behavioral Programming](http://www.b-prog.org/) - introduces behavioral programming.
* [BPjs Google group](https://groups.google.com/forum/#!forum/bpjs)
