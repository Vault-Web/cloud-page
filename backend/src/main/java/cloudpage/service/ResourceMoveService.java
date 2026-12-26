package cloudpage.service;

import cloudpage.exceptions.ResourceAlreadyExistsException;
import cloudpage.model.SecureSend;
import cloudpage.repository.ResourceShareRepository;
import cloudpage.repository.SecureSendRepository;
import cloudpage.util.FileUtils;
import java.io.IOException;
import java.nio.file.Path;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ResourceMoveService {
  private final ResourceShareRepository shares;
  private final SecureSendRepository sends;

  @Transactional(rollbackFor = IOException.class)
  public void move(String rootPath, String ownerId, String source, String target)
      throws IOException {
    FileUtils.move(rootPath, source, target, (from, to) -> moveShares(ownerId, from, to));
    sends.flush();
  }

  private void moveShares(String ownerId, Path from, Path to) {
    String source = from.toString();
    String target = to.toString();
    String separator = from.getFileSystem().getSeparator();
    // An empty destination can still have a grant for a previously deleted item.
    if (shares.hasGrantAtOrBelow(ownerId, target, target + separator)) {
      throw new ResourceAlreadyExistsException("Destination already exists: " + target);
    }
    String name = to.getFileName().toString();
    shares.movePaths(ownerId, source, source + separator, target, name);
    for (SecureSend link : sends.lockForMove(ownerId, source, source + separator)) {
      Path path = Path.of(link.getRelativeFilePath());
      link.setRelativeFilePath(to.resolve(from.relativize(path)).toString());
      if (path.equals(from)) {
        link.setDisplayName(name);
      }
    }
  }
}
