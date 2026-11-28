"""The full KNU installation must stay Torch-free only on Apple Silicon."""
from pathlib import Path
from packaging.markers import default_environment
from packaging.requirements import Requirement
import pytest


@pytest.mark.parametrize('system,machine,uses_mlx',[
    ('darwin','arm64',True),('darwin','aarch64',True),('darwin','x86_64',False),
    ('linux','aarch64',False),('linux','x86_64',False),('win32','AMD64',False)])
def test_full_api_install_platform_dependencies(system,machine,uses_mlx):
    env={**default_environment(),'sys_platform':system,'platform_machine':machine}
    requirements=[Requirement(line.strip()) for line in (Path(__file__).parents[1]/'requirements.txt').read_text().splitlines()
                  if line and not line.startswith(('#','-'))]
    active={r.name for r in requirements if r.marker is None or r.marker.evaluate(env)}
    torch={'torch','torchvision','sentence-transformers','accelerate'};mlx={'mlx','mlx-vlm'}
    assert torch.isdisjoint(active) if uses_mlx else torch<=active
    assert mlx<=active if uses_mlx else mlx.isdisjoint(active)
