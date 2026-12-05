"""UNRUN focused successor controls. Reuse the accepted metadata-only fixture.

The retained 20-case class is not imported into this module or rerun. The fixture
AST-loads the pinned production helper and reads only pinned closed JSON facts.
"""
import copy
import unittest
from test_ordinary_k2_binding import Fixture, need, identity


class PhysicalSourceBytesContract(unittest.TestCase):
    def data(self):
        f=Fixture();manifest=f.record('TEST','sourceInputs');command=f.record('TEST','sourceCommand')
        generated=f.read(manifest['testJavaProfile'])['file']
        return f,manifest,command,generated

    def test_original_current_test_metadata_now_qualifies(self):
        f,manifest,command,generated=self.data()
        _,selected,declared=f.qualify('TEST')
        self.assertEqual(len(selected),command['counts']['selected'])
        self.assertEqual(len(declared),command['counts']['physicalTestDeclarations'])
        self.assertEqual(sum(x['bytes'] for x in manifest['kotlinSources']+manifest['reusedTestJavaSources'])
                         -generated['bytes'],command['counts']['sourceBytes'])

    def test_generated_source_still_counts_as_k2_contributor(self):
        f,manifest,command,generated=self.data()
        counts,*_=f.ns['test_counts'](manifest,command,need,identity,generated)
        self.assertEqual(counts['k2ContributorCount'],len(manifest['kotlinSources'])+len(manifest['reusedTestJavaSources']))
        self.assertEqual(counts['k2ContributorCount']-counts['sourceFileCount'],1)

    def test_generated_inclusive_physical_byte_claim_refuses(self):
        f,manifest,command,generated=self.data();changed=copy.deepcopy(command)
        changed['counts']['sourceBytes']+=generated['bytes']
        with self.assertRaises(ValueError):f.ns['test_counts'](manifest,changed,need,identity,generated)

    def test_foreign_generated_identity_cannot_exclude_bytes(self):
        f,manifest,command,generated=self.data();foreign=dict(generated,sha256='0'*64)
        with self.assertRaises(ValueError):f.ns['test_counts'](manifest,command,need,identity,foreign)

    def test_same_basename_different_identity_remains_physical(self):
        f,manifest,command,generated=self.data();changed=copy.deepcopy(manifest)
        physical=next(row for row in changed['reusedTestJavaSources'] if identity(row)!=identity(generated))
        physical['path']='/metadata-only/physical-other/BuildConfig.java'
        # Only the literal generated identity is excluded, never its basename.
        counts,*_=f.ns['test_counts'](changed,command,need,identity,generated)
        self.assertEqual(counts['sourceFileCount'],command['counts']['sourceFiles'])


if __name__=='__main__':unittest.main(verbosity=2)
