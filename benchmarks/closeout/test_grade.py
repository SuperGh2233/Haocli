"""Reject bad grading evidence even when a subprocess reports success."""
from pathlib import Path
import tempfile
import unittest

from grade import check_scope, files, read_results


class GraderTest(unittest.TestCase):
    def test_scope(self):
        old = {'src/X.java':'a','pom.xml':'locked'}
        check_scope(old,dict(old,**{'src/X.java':'b'}),'src/X.java')
        for changed in (dict(old,extra='x'),dict(old,**{'pom.xml':'tampered'}),{'pom.xml':'locked'}):
            with self.assertRaises(ValueError):
                check_scope(old,changed,'src/X.java')

    def test_symlink(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root/'src').symlink_to(root)
            with self.assertRaises(ValueError):
                files(root)

    def test_reports(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            reports = root/'target/surefire-reports'
            reports.mkdir(parents=True)
            report = reports/'TEST-x.Suite.xml'
            with self.assertRaises(ValueError):
                read_results(root,'Suite',1)
            for tag in ('<error/>','<skipped/>','<failure/>',''):
                report.write_text('<testsuite tests="1" failures="0" skipped="0" errors="0">'
                                  f'<testcase name="only">{tag}</testcase></testsuite>')
                if tag:
                    with self.assertRaises(ValueError):
                        read_results(root,'Suite',1)
                else:
                    self.assertEqual([],read_results(root,'Suite',1))
                    with self.assertRaises(ValueError):
                        read_results(root,'Suite',2)


if __name__=='__main__':
    unittest.main()
